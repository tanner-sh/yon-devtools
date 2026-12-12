package com.tanner.extend.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.text.StringUtil
import com.tanner.base.BusinessException
import com.tanner.base.UapHomeProfileDetector
import com.tanner.base.UapProjectEnvironment
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Locale
import kotlin.streams.asSequence

object ExtendCopyUtil {

    @JvmField
    val HOME_CONFIG_FILE_PATH: String =
        File.separator + "hotwebs" + File.separator + "nccloud" + File.separator + "WEB-INF" +
                File.separator + "extend" + File.separator + "yyconfig"

    @JvmStatic
    @Throws(Exception::class)
    fun copyToNCHome(event: AnActionEvent): Int {
        val env = UapProjectEnvironment.getInstance(event.project)
        val homePath = env?.uapHomePath
        if (StringUtil.isEmptyOrSpaces(homePath)) {
            throw BusinessException("Not set NC Home")
        }
        val selected = event.getData(CommonDataKeys.VIRTUAL_FILE)
            ?: throw BusinessException("请选择鉴权文件或目录")
        return copyToNCHome(homePath, Path.of(selected.path), env?.activeWebApp, null)
    }

    @JvmStatic
    @Throws(Exception::class)
    fun copyToNCHome(homePath: String?, selected: Path?, indicator: ProgressIndicator?): Int {
        return copyToNCHome(homePath, selected, null, indicator)
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun resolveTargetYyconfigRoot(homePath: String, activeWebApp: String? = null): Path {
        val profile = UapHomeProfileDetector.detect(homePath)
        val extendDir = profile?.resolveExtendDirStrictly(activeWebApp)
        if (extendDir != null) {
            return extendDir.resolve("yyconfig").toAbsolutePath().normalize()
        }
        return Path.of(homePath + HOME_CONFIG_FILE_PATH).toAbsolutePath().normalize()
    }

    @JvmStatic
    @Throws(Exception::class)
    fun copyToNCHome(
        homePath: String?,
        selected: Path?,
        activeWebApp: String?,
        indicator: ProgressIndicator?
    ): Int {
        if (StringUtil.isEmptyOrSpaces(homePath)) {
            throw BusinessException("Not set NC Home")
        }
        if (selected == null) {
            throw BusinessException("请选择鉴权文件或目录")
        }
        val source = selected.toAbsolutePath().normalize()
        val targetRoot = resolveTargetYyconfigRoot(homePath!!, activeWebApp)
        val files: List<Path> = if (Files.isDirectory(source)) {
            Files.walk(source).use { stream ->
                stream.asSequence()
                    .onEach { checkCanceled(indicator) }
                    .filter { Files.isRegularFile(it) }
                    .filter { it.fileName.toString().lowercase(Locale.ROOT).endsWith(".xml") }
                    .sorted()
                    .toList()
            }
        } else {
            listOf(source)
        }

        // Pre-validate & group by effective target key BEFORE writing anything to disk:
        // on case-insensitive volumes (e.g. macOS APFS default, Windows NTFS), paths differing only by case
        // (including parent directory segments) collide on disk and MUST be checked before the first write.
        val caseInsensitiveVolume = isCaseInsensitiveFileSystem(targetRoot)
        val groupedByKey = LinkedHashMap<String, Pair<Path, MutableList<Path>>>()
        for (file in files) {
            checkCanceled(indicator)
            if (!file.fileName.toString().lowercase(Locale.ROOT).endsWith(".xml")) {
                continue
            }
            val relative = relativeAfterSegment(file, "yyconfig") ?: continue
            val target = targetRoot.resolve(relative).normalize()
            if (!target.startsWith(targetRoot)) {
                throw BusinessException("非法鉴权文件路径: $file")
            }
            val key = if (caseInsensitiveVolume) target.toString().lowercase(Locale.ROOT) else target.toString()
            groupedByKey.computeIfAbsent(key) { target to ArrayList() }.second.add(file)
        }

        val uniqueWrites = ArrayList<Pair<Path, Path>>(groupedByKey.size)
        for ((_, entry) in groupedByKey) {
            checkCanceled(indicator)
            val (target, sources) = entry
            if (sources.size > 1) {
                val firstBytes = Files.readAllBytes(sources[0])
                for (i in 1 until sources.size) {
                    val otherBytes = Files.readAllBytes(sources[i])
                    if (!firstBytes.contentEquals(otherBytes)) {
                        throw BusinessException(
                            "检测到鉴权同步目标路径冲突（文件内容不同），已中止写入：\n" +
                                "目标路径: $target\n" +
                                "冲突来源:\n" +
                                sources.joinToString("\n") { "  - $it" }
                        )
                    }
                }
            }
            uniqueWrites.add(sources[0] to target)
        }

        var copied = 0
        for ((srcFile, target) in uniqueWrites) {
            checkCanceled(indicator)
            Files.createDirectories(target.parent)
            Files.copy(srcFile, target, StandardCopyOption.REPLACE_EXISTING)
            copied++
        }
        return copied
    }

    private fun checkCanceled(indicator: ProgressIndicator?) {
        indicator?.checkCanceled()
    }

    @JvmStatic
    internal fun isCaseInsensitiveFileSystem(path: Path): Boolean {
        var existing: Path? = path.toAbsolutePath().normalize()
        while (existing != null && !Files.exists(existing)) {
            existing = existing.parent
        }
        var cursor = existing
        while (cursor != null && cursor.parent != null) {
            val name = cursor.fileName?.toString().orEmpty()
            val toggled = toggleFirstAsciiLetterCase(name)
            if (toggled != null && toggled != name) {
                val sibling = cursor.resolveSibling(toggled)
                val same = runCatching { Files.exists(sibling) && Files.isSameFile(cursor, sibling) }.getOrNull()
                if (same != null) {
                    return same
                }
            }
            cursor = cursor.parent
        }
        return !SystemInfo.isFileSystemCaseSensitive
    }

    private fun toggleFirstAsciiLetterCase(name: String): String? {
        val chars = name.toCharArray()
        for (i in chars.indices) {
            val c = chars[i]
            if (c in 'a'..'z') {
                chars[i] = c.uppercaseChar()
                return String(chars)
            }
            if (c in 'A'..'Z') {
                chars[i] = c.lowercaseChar()
                return String(chars)
            }
        }
        return null
    }

    private fun relativeAfterSegment(path: Path, segment: String): Path? {
        for (i in path.nameCount - 2 downTo 0) {
            if (segment == path.getName(i).toString() && i + 1 < path.nameCount) {
                return path.subpath(i + 1, path.nameCount)
            }
        }
        return null
    }
}
