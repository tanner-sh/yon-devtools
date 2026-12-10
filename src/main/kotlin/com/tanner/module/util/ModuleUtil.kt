package com.tanner.module.util

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Pair
import com.tanner.base.BusinessException
import com.tanner.base.ProjectManager
import com.tanner.module.UapModuleBuilder
import java.io.File

class ModuleUtil {

    /**
     * 选中目录转换为module
     */
    @Throws(BusinessException::class)
    fun coverToModule(project: Project, filePath: String) {
        val file = File(filePath)
        var moduleFileName = getModuleFileName(file)
        //0 是常规java模块，1是nc模块，2是maven模块
        var moduleType = MODULE_TYPE_JAVA
        if (moduleFileName.startsWith("nc_")) {
            moduleFileName = moduleFileName.substring(3)
            moduleType = MODULE_TYPE_NC
        } else if (moduleFileName.startsWith("maven_")) {
            moduleFileName = moduleFileName.substring(6)
            moduleType = MODULE_TYPE_MAVEN
        }
        val libraries = ProjectManager.getInstance().getProjectLibraries(project)
        val module = ProjectManager.getInstance().getModule(project, file.name)
        if (module == null) {
            //创建module
            val builder = UapModuleBuilder()
            builder.moduleFilePath = filePath + File.separator + moduleFileName
            builder.contentEntryPath = filePath
            builder.name = file.name
            val list = getSourcePathList(moduleType, filePath)
            builder.setSourcePaths(list)
            builder.setLibraries(libraries)
            builder.commitModule(project, null)
        }
    }

    /**
     * 扫描source目录
     *
     * @param moduleType moduleType
     * @param modulePath modulePath
     * @return List<Pair < String, String>>
     */
    private fun getSourcePathList(moduleType: Int, modulePath: String): List<Pair<String, String>> {
        return when (moduleType) {
            MODULE_TYPE_NC -> scanNCSourcePath(modulePath)
            MODULE_TYPE_MAVEN -> listOf(Pair("$modulePath/src/main/java", ""))
            else -> listOf(Pair("$modulePath/src", ""))
        }
    }

    private fun scanNCSourcePath(modulePath: String): List<Pair<String, String>> {
        val list = ArrayList<Pair<String, String>>()
        val moduleFile = File(modulePath)
        val componentFiles = moduleFile.listFiles() ?: return list
        for (componentFile in componentFiles) {
            if (componentFile.isFile) {
                continue
            }
            val file = File(componentFile.path + File.separator + "component.xml")
            //如果模块下边组件文件存在
            if (file.exists()) {
                val srcFile = File(file.parent + File.separator + "src")
                if (srcFile.exists()) {
                    val sourceDirectories = srcFile.listFiles() ?: continue
                    for (f in sourceDirectories) {
                        if (f.name == "client" || f.name == "public" || f.name == "private") {
                            list.add(Pair(f.path, ""))
                        }
                    }
                }
            }
        }
        return list
    }

    private fun getModuleFileName(file: File): String {
        var moduleName = file.name
        val path = file.path
        val ncModulePath = path + File.separator + "META-INF" + File.separator + "module.xml"
        val mavenModulePath = path + File.separator + "pom.xml"
        try {
            val mavenModuleFile = File(mavenModulePath)
            val ncModuleFile = File(ncModulePath)
            if (ncModuleFile.exists()) {
                moduleName = "nc_" + file.name
            } else if (mavenModuleFile.exists()) {
                moduleName = "maven_" + file.name
            }
        } catch (ignored: Exception) {
        }
        moduleName += ".iml"
        return moduleName
    }

    companion object {
        /**
         * 普通java模块
         */
        const val MODULE_TYPE_JAVA: Int = 0

        /**
         * nc模块
         */
        const val MODULE_TYPE_NC: Int = 1

        /**
         * maven模块
         */
        const val MODULE_TYPE_MAVEN: Int = 2
    }
}
