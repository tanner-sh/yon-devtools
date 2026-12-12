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
    fun resolveTargetYyconfigRoot(homePath: String, activeWebApp: String? = null): Path {
        val profile = UapHomeProfileDetector.detect(homePath)
        val extendDir = profile?.resolveExtendDir(activeWebApp)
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
                    .toList()
            }
        } else {
            listOf(source)
        }
        var copied = 0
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
            Files.createDirectories(target.parent)
            Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING)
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
