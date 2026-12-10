package com.tanner.langsearch

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressIndicator
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.jar.JarFile
import java.util.regex.Pattern

object SearchAction {

    private val LOG = Logger.getInstance(SearchAction::class.java)
    private const val MAX_CACHED_JARS = 512
    private val JAR_CACHE: MutableMap<String, CachedJarResources> = ConcurrentHashMap()
    private val LINE_BREAK: Pattern = Pattern.compile("\\R")

    @JvmStatic
    fun scanLanguageJars(
        homePath: String?,
        searchValue: String?,
        indicator: ProgressIndicator?,
        warnings: MutableList<String>
    ): List<LangInfo> {
        if (homePath == null || homePath.isBlank() || searchValue == null || searchValue.isEmpty()) {
            return emptyList()
        }
        val langDir = Path.of(homePath, "langlib")
        if (!Files.isDirectory(langDir)) {
            return emptyList()
        }
        val jarFiles: List<File> = try {
            Files.walk(langDir).use { walk ->
                walk.filter { Files.isRegularFile(it) }
                    .filter { it.fileName.toString().endsWith(".jar") }
                    .map { it.toFile() }
                    .toList()
            }
        } catch (e: IOException) {
            warnings.add(langDir.toString() + ": " + e.message)
            LOG.warn("Failed to list language directory: $langDir", e)
            return emptyList()
        }

        val matchedLangs = ArrayList<LangInfo>()
        for (file in jarFiles) {
            checkCanceled(indicator)
            val entries = loadOrGetCachedJarEntries(file, indicator, warnings)
            val jarPath = file.path
            for (entry in entries) {
                checkCanceled(indicator)
                val lines = entry.lines
                for (i in lines.indices) {
                    if (lines[i].contains(searchValue)) {
                        matchedLangs.add(
                            LangInfo(
                                i + 1,
                                jarPath,
                                entry.entryName,
                                entry.language,
                                lines[i]
                            )
                        )
                    }
                }
            }
        }
        return matchedLangs
    }

    private fun loadOrGetCachedJarEntries(
        file: File,
        indicator: ProgressIndicator?,
        warnings: MutableList<String>
    ): List<DecodedPropertyEntry> {
        val normalizedPath = file.toPath().toAbsolutePath().normalize().toString()
        val lastModified = file.lastModified()
        val size = file.length()
        val cached = JAR_CACHE[normalizedPath]
        if (cached != null && cached.lastModified == lastModified && cached.size == size) {
            return cached.entries
        }

        val parsed = ArrayList<DecodedPropertyEntry>()
        try {
            JarFile(file).use { jarFile ->
                val entries = jarFile.entries()
                val displayPath = file.path
                while (entries.hasMoreElements()) {
                    checkCanceled(indicator)
                    val entry = entries.nextElement()
                    if (!entry.isDirectory && entry.name.endsWith(".properties")) {
                        jarFile.getInputStream(entry).use { input ->
                            val lines = decodeLines(input.readAllBytes())
                            if (lines.isNotEmpty()) {
                                val language = detectLanguage(displayPath, entry.name)
                                parsed.add(DecodedPropertyEntry(entry.name, language, lines))
                            }
                        }
                    }
                }
            }
        } catch (exception: IOException) {
            val warning = file.path + ": " + exception.message
            warnings.add(warning)
            LOG.warn("Failed to read language JAR: $file", exception)
            return emptyList()
        }

        if (JAR_CACHE.size >= MAX_CACHED_JARS) {
            JAR_CACHE.clear()
        }
        val immutableEntries = parsed.toList()
        JAR_CACHE[normalizedPath] = CachedJarResources(lastModified, size, immutableEntries)
        return immutableEntries
    }

    private fun checkCanceled(indicator: ProgressIndicator?) {
        indicator?.checkCanceled()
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

    @JvmStatic
    fun cachedJarCountForTest(): Int {
        return JAR_CACHE.size
    }

    @JvmStatic
    fun clearCacheForTest() {
        JAR_CACHE.clear()
    }

    private class DecodedPropertyEntry(val entryName: String, val language: String, val lines: Array<String>)

    private class CachedJarResources(val lastModified: Long, val size: Long, val entries: List<DecodedPropertyEntry>)

    @JvmRecord
    data class LineMatch(val lineNumber: Int, val text: String)
}
