package com.tanner.upm.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.module.Module
import com.intellij.openapi.progress.ProgressIndicator
import com.tanner.base.BaseUtil
import com.tanner.base.ModuleRootUtil
import com.tanner.base.UapProjectEnvironment
import com.tanner.base.XmlUtil
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.stream.Stream
import kotlin.streams.asSequence

class EjbConfCopyUtil {

    /**
     * 递归路径获取可导出的文件
     *
     * @param filePath filePath
     */
    @Throws(IOException::class)
    private fun getFileUrl(filePath: String, indicator: ProgressIndicator?): Set<String> {
        val source = Path.of(filePath).toAbsolutePath().normalize()
        if (!Files.exists(source)) {
            return emptySet()
        }
        val paths: Stream<Path> = if (Files.isDirectory(source)) Files.walk(source) else Stream.of(source)
        return paths.use { stream ->
            stream.asSequence()
                .onEach { checkCanceled(indicator) }
                .filter { Files.isRegularFile(it) }
                .filter { path ->
                    val name = path.fileName.toString()
                    val parent = path.parent
                    (name.endsWith(".rest") || name.endsWith(".upm")) &&
                            parent != null &&
                            "META-INF" == parent.fileName.toString()
                }
                .mapTo(LinkedHashSet()) { it.toString() }
        }
    }

    /**
     * 只拷贝选中的模块的upm文件到home
     *
     * @param event event
     */
    @Throws(Exception::class)
    fun copy(event: AnActionEvent): Int {
        val homePath = UapProjectEnvironment.getInstance(event.project)?.uapHomePath.orEmpty()
        if (isJavaBlank(homePath)) {
            throw IllegalArgumentException("Not set NC Home")
        }
        val module = BaseUtil.getModule(event)
        val ncModuleName = getNCModuleName(module)
        if (ncModuleName == null || isJavaBlank(ncModuleName)) {
            throw IllegalArgumentException("Can't determine NC module name")
        }
        val selected = event.getData(CommonDataKeys.VIRTUAL_FILE)
            ?: throw IllegalArgumentException("请选择 UPM/REST 文件或目录")
        return copy(homePath, ncModuleName, selected.path, null)
    }

    @Throws(Exception::class)
    fun copy(
        homePath: String?, ncModuleName: String?, selectedPath: String?,
        indicator: ProgressIndicator?
    ): Int {
        if (homePath == null || isJavaBlank(homePath)) {
            throw IllegalArgumentException("Not set NC Home")
        }
        if (ncModuleName == null || isJavaBlank(ncModuleName)) {
            throw IllegalArgumentException("Can't determine NC module name")
        }
        if (selectedPath == null || isJavaBlank(selectedPath)) {
            throw IllegalArgumentException("请选择 UPM/REST 文件或目录")
        }
        val moduleSegment = Path.of(ncModuleName)
        if (moduleSegment.isAbsolute || moduleSegment.nameCount != 1 ||
            "." == ncModuleName || ".." == ncModuleName
        ) {
            throw IllegalArgumentException("非法 NC 模块名称: $ncModuleName")
        }
        val modulesRoot = Path.of(homePath, "modules").toAbsolutePath().normalize()
        val targetRoot = modulesRoot.resolve(moduleSegment).resolve("META-INF").normalize()
        if (!targetRoot.startsWith(modulesRoot)) {
            throw IllegalArgumentException("非法 NC 模块名称: $ncModuleName")
        }
        Files.createDirectories(targetRoot)
        val fileUrls = getFileUrl(selectedPath, indicator)
        val errorList: MutableList<String> = ArrayList()
        var copied = 0
        for (fileUrl in fileUrls) {
            checkCanceled(indicator)
            val file = File(fileUrl)
            try {
                // 逐个拷贝到home
                Files.copy(file.toPath(), targetRoot.resolve(file.name), StandardCopyOption.REPLACE_EXISTING)
                copied++
            } catch (ignored: IOException) {
                errorList.add(file.name)
            }
        }
        if (errorList.isNotEmpty()) {
            throw IOException("文件" + errorList + "拷贝出错")
        }
        return copied
    }

    private fun checkCanceled(indicator: ProgressIndicator?) {
        indicator?.checkCanceled()
    }

    /**
     * 与 Java `String.isBlank()` 语义一致（仅 [Character.isWhitespace]），
     * 避免 Kotlin `isBlank()` 额外将不换行空格等 space char 视为空白而改变校验结果。
     */
    private fun isJavaBlank(value: String): Boolean = value.all { Character.isWhitespace(it) }

    /**
     * 获取nc模块名称
     *
     * @param module
     * @return
     */
    fun getNCModuleName(module: Module): String? {
        var ncModuleName: String? = null
        val moduleRoot = ModuleRootUtil.findPrimaryContentRoot(module) ?: return null
        val modulePath = moduleRoot.path
        try {
            val file = File(modulePath + File.separator + "META-INF" + File.separator + "module.xml")
            if (file.exists()) {
                val doc = FileInputStream(file).use { XmlUtil.parse(it) }
                val root = doc.documentElement
                ncModuleName = root.getAttribute("name")
            }
        } catch (ignored: Exception) {
            //抛错就认为不是nc项目
        }
        return ncModuleName
    }
}
