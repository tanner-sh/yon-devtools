package com.tanner.extend.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.util.text.StringUtil
import com.tanner.base.BusinessException
import com.tanner.base.UapHomeProfileDetector
import com.tanner.base.UapProjectEnvironment
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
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
                    .filter { it.fileName.toString().endsWith(".xml") }
                    .sorted()
                    .toList()
            }
        } else {
            listOf(source)
        }

        // Pre-validate & group by target path BEFORE writing anything to disk:
        // reject differing-content collisions across components and deduplicate identical content.
        val groupedByTarget = LinkedHashMap<Path, MutableList<Path>>()
        for (file in files) {
            checkCanceled(indicator)
            if (!file.fileName.toString().endsWith(".xml")) {
                continue
            }
            val relative = relativeAfterSegment(file, "yyconfig") ?: continue
            val target = targetRoot.resolve(relative).normalize()
            if (!target.startsWith(targetRoot)) {
                throw BusinessException("非法鉴权文件路径: $file")
            }
            groupedByTarget.computeIfAbsent(target) { ArrayList() }.add(file)
        }

        val uniqueWrites = ArrayList<Pair<Path, Path>>(groupedByTarget.size)
        for ((target, sources) in groupedByTarget) {
            checkCanceled(indicator)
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

    private fun relativeAfterSegment(path: Path, segment: String): Path? {
        for (i in path.nameCount - 2 downTo 0) {
            if (segment == path.getName(i).toString() && i + 1 < path.nameCount) {
                return path.subpath(i + 1, path.nameCount)
            }
        }
        return null
    }
}
