package com.tanner.langsearch

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressIndicator
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.FileVisitResult
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.atomic.AtomicReference
import java.util.jar.JarFile
import java.util.regex.Pattern

object SearchAction {

    private val LOG = Logger.getInstance(SearchAction::class.java)
    private val LINE_BREAK: Pattern = Pattern.compile("\\R")

    /** Keep the portion that fits, rather than evicting the previous JAR on every sequential scan. */
    class Index(private val budget: Long = 64L * 1024 * 1024) {
        private val cache = AtomicReference<Map<String, CachedJarResources>>(emptyMap())

        fun clear() = cache.set(emptyMap())

        fun cachedJarCount(): Int = cache.get().size

        fun invalidate(paths: Set<String>) {
            if (paths.isEmpty()) return
            cache.updateAndGet { current ->
                if (paths.any { it in current }) current - paths else current
            }
        }

        fun scanLanguageJars(
            homePath: String?,
            searchValue: String?,
            indicator: ProgressIndicator?,
            warnings: MutableList<String>
        ): List<LangInfo> {
            if (homePath.isNullOrBlank() || searchValue.isNullOrEmpty()) return emptyList()
            val root = Path.of(homePath, "langlib").toAbsolutePath().normalize()
            if (!Files.isDirectory(root)) {
                clear()
                return emptyList()
            }
            val previous = cache.get()
            val next = HashMap<String, CachedJarResources>()
            var remaining = budget
            val matches = ArrayList<LangInfo>()
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    indicator?.checkCanceled()
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    indicator?.checkCanceled()
                    if (!file.fileName.toString().endsWith(".jar")) return FileVisitResult.CONTINUE
                    val actual = if (attrs.isSymbolicLink) {
                        try {
                            Files.readAttributes(file, BasicFileAttributes::class.java)
                        } catch (e: IOException) {
                            return visitFileFailed(file, e)
                        }
                    } else attrs
                    if (!actual.isRegularFile) return FileVisitResult.CONTINUE
                    val path = file.toFile().invariantSeparatorsPath
                    val cached = previous[path]
                    val jar = if (cached != null && cached.modified == actual.lastModifiedTime() &&
                        cached.size == actual.size() && cached.key == actual.fileKey()
                    ) cached else {
                        try {
                            readJar(file, actual, indicator)
                        } catch (e: IOException) {
                            return visitFileFailed(file, e)
                        }
                    }
                    if (jar.weight <= remaining) {
                        next[path] = jar
                        remaining -= jar.weight
                    }
                    for (entry in jar.entries) {
                        for ((index, line) in entry.lines.withIndex()) {
                            if (index % 512 == 0) indicator?.checkCanceled()
                            if (line.contains(searchValue)) {
                                matches.add(LangInfo(index + 1, file.toString(), entry.entryName, entry.language, line))
                            }
                        }
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    warnings.add("$file: ${exc.message}")
                    LOG.warn("Failed to read language resources: $file", exc)
                    return FileVisitResult.CONTINUE
                }
            })
            // Only retain files still present in this Home, unless a VFS event raced this scan.
            cache.compareAndSet(previous, next)
            return matches
        }
    }

    private fun readJar(file: Path, attrs: BasicFileAttributes, indicator: ProgressIndicator?): CachedJarResources {
        val parsed = ArrayList<DecodedPropertyEntry>()
        var weight = 512L + 2L * file.toString().length
        JarFile(file.toFile()).use { jar ->
            for (entry in jar.entries()) {
                indicator?.checkCanceled()
                if (entry.isDirectory || !entry.name.endsWith(".properties")) continue
                val lines = jar.getInputStream(entry).use { decodeLines(it.readAllBytes()) }
                if (lines.isEmpty()) continue
                // Approximate decoded UTF-16 data, strings, array references and entry metadata.
                weight += 192L + 2L * entry.name.length + lines.sumOf { 56L + 2L * it.length }
                parsed.add(DecodedPropertyEntry(entry.name, detectLanguage(file.toString(), entry.name), lines))
            }
        }
        return CachedJarResources(attrs.lastModifiedTime(), attrs.size(), attrs.fileKey(), parsed, weight)
    }

    private fun detectLanguage(path: String, text: String): String {
        if (path.contains("simpchn") || text.contains("simpchn")) {
            return "简体中文"
        } else if (path.contains("tradchn") || text.contains("tradchn")) {
            return "繁体中文"
        } else if (path.contains("english") || text.contains("english")) {
            return "英文"
        }
        return "-"
    }

    @JvmStatic
    fun findMatchingLines(content: ByteArray, searchValue: String): List<LineMatch> {
        for (charset in candidateCharsets(content)) {
            try {
                val lines = decodeLinesWithCharset(content, charset)
                val matches = ArrayList<LineMatch>()
                for (i in lines.indices) {
                    if (lines[i].contains(searchValue)) {
                        matches.add(LineMatch(i + 1, lines[i]))
                    }
                }
                if (matches.isNotEmpty()) {
                    return matches
                }
            } catch (ignored: CharacterCodingException) {
                // Try the next supported language-pack encoding.
            }
        }
        return emptyList()
    }

    private fun decodeLines(content: ByteArray): Array<String> {
        for (charset in candidateCharsets(content)) {
            try {
                return decodeLinesWithCharset(content, charset)
            } catch (ignored: CharacterCodingException) {
                // Try next charset
            }
        }
        return emptyArray()
    }

    @Throws(CharacterCodingException::class)
    private fun decodeLinesWithCharset(content: ByteArray, charset: Charset): Array<String> {
        var text = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(content))
            .toString()
        if (text.isNotEmpty() && text[0] == '\uFEFF') {
            text = text.substring(1)
        }
        return LINE_BREAK.split(text, -1)
    }

    private fun candidateCharsets(content: ByteArray): Set<Charset> {
        val charsets = LinkedHashSet<Charset>()
        if (startsWith(content, 0xFE.toByte(), 0xFF.toByte())) {
            charsets.add(StandardCharsets.UTF_16BE)
        } else if (startsWith(content, 0xFF.toByte(), 0xFE.toByte())) {
            charsets.add(StandardCharsets.UTF_16LE)
        } else if (startsWith(content, 0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())) {
            charsets.add(StandardCharsets.UTF_8)
        } else if (looksLikeUtf16Be(content)) {
            charsets.add(StandardCharsets.UTF_16BE)
        } else if (looksLikeUtf16Le(content)) {
            charsets.add(StandardCharsets.UTF_16LE)
        }
        charsets.add(StandardCharsets.UTF_8)
        charsets.add(Charset.forName("GB18030"))
        charsets.add(StandardCharsets.UTF_16BE)
        charsets.add(StandardCharsets.UTF_16LE)
        charsets.add(StandardCharsets.ISO_8859_1)
        return charsets
    }

    private fun looksLikeUtf16Be(content: ByteArray): Boolean {
        val samplePairs = minOf(content.size / 2, 64)
        var evenNulls = 0
        for (i in 0 until samplePairs) {
            if (content[i * 2].toInt() == 0 && content[i * 2 + 1].toInt() != 0) {
                evenNulls++
            }
        }
        return evenNulls >= 2
    }

    private fun looksLikeUtf16Le(content: ByteArray): Boolean {
        val samplePairs = minOf(content.size / 2, 64)
        var oddNulls = 0
        for (i in 0 until samplePairs) {
            if (content[i * 2].toInt() != 0 && content[i * 2 + 1].toInt() == 0) {
                oddNulls++
            }
        }
        return oddNulls >= 2
    }

    private fun startsWith(content: ByteArray, vararg prefix: Byte): Boolean {
        return content.size >= prefix.size &&
                content.copyOf(prefix.size).contentEquals(prefix)
    }

    private class DecodedPropertyEntry(val entryName: String, val language: String, val lines: Array<String>)

    private class CachedJarResources(
        val modified: FileTime,
        val size: Long,
        val key: Any?,
        val entries: List<DecodedPropertyEntry>,
        val weight: Long
    )

    @JvmRecord
    data class LineMatch(val lineNumber: Int, val text: String)
}
