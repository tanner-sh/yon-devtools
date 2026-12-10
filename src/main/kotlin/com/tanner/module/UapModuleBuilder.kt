package com.tanner.module

import com.intellij.ide.util.projectWizard.ModuleBuilder
import com.intellij.ide.util.projectWizard.ModuleWizardStep
import com.intellij.ide.util.projectWizard.WizardContext
import com.intellij.openapi.Disposable
import com.intellij.openapi.module.JavaModuleType
import com.intellij.openapi.module.ModifiableModuleModel
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleType
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.projectRoots.JavaSdk
import com.intellij.openapi.roots.CompilerModuleExtension
import com.intellij.openapi.roots.LanguageLevelProjectExtension
import com.intellij.openapi.roots.ModifiableRootModel
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.roots.libraries.Library
import com.intellij.openapi.roots.ui.configuration.ModulesProvider
import com.intellij.openapi.util.Pair
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.tanner.base.ConfigureFileUtil
import com.tanner.ui.UapIcons
import com.tanner.ui.UapNotifications
import java.io.File
import java.io.IOException
import java.text.MessageFormat
import javax.swing.Icon

/**
 * ncc 模块创建器 用于将含有src的目录转为依赖nc的可调试java module
 */
class UapModuleBuilder : ModuleBuilder() {

    private var mySourcePaths: MutableList<Pair<String, String>>? = null
    private var libraries: Array<Library>? = null
    private var myCompilerOutputPath: String? = null
    private var wizardConfigured = false
    private var wizardNcModuleCode: String? = null
    private var wizardBindClasspath = true

    fun markWizardConfigured(ncModuleCode: String?, bindClasspath: Boolean) {
        this.wizardConfigured = true
        this.wizardNcModuleCode = ncModuleCode
        this.wizardBindClasspath = bindClasspath
    }

    override fun getBuilderId(): String? = "yon.uap.module.builder"

    override fun getPresentableName(): String = "UAP 模块"

    override fun getDescription(): String = "创建面向 UAP、NC6x 与 NCC 开发的业务模块，自动生成 META-INF/module.xml"

    override fun getNodeIcon(): Icon = UapIcons.ACTION_LOGO

    override fun getCustomOptionsStep(context: WizardContext?, parentDisposable: Disposable?): ModuleWizardStep? =
        UapModuleWizardStep(this)

    override fun getModuleType(): ModuleType<*> = JavaModuleType.getModuleType()

    override fun commit(
        project: Project, model: ModifiableModuleModel?,
        modulesProvider: ModulesProvider?
    ): List<Module>? {
        val extension = LanguageLevelProjectExtension.getInstance(
            ProjectManager.getInstance().defaultProject
        )
        val aDefault: Boolean? = extension.default
        val instance = LanguageLevelProjectExtension.getInstance(project)
        if (aDefault != null && !aDefault) {
            instance.languageLevel = extension.languageLevel
        } else {
            val sdk = ProjectRootManager.getInstance(project).projectSdk
            if (sdk != null) {
                val version = JavaSdk.getInstance().getVersion(sdk)
                if (version != null) {
                    instance.languageLevel = version.maxLanguageLevel
                    instance.default = true
                }
            }
        }
        val modules = super.commit(project, model, modulesProvider)
        if (wizardConfigured && !modules.isNullOrEmpty()) {
            initializeWizardModule(project, modules[0])
        }
        return modules
    }

    private fun initializeWizardModule(project: Project, createdModule: Module) {
        val contentEntryPath = contentEntryPath
        if (contentEntryPath == null || StringUtil.isEmptyOrSpaces(contentEntryPath)) {
            return
        }
        try {
            val code = wizardNcModuleCode
            val ncCode = if (code == null || StringUtil.isEmptyOrSpaces(code)) createdModule.name else code
            val util = ConfigureFileUtil()
            val metaInfDir = File(contentEntryPath, "META-INF")
            metaInfDir.mkdirs()
            val moduleXml = File(metaInfDir, "module.xml")
            if (!moduleXml.exists()) {
                val template = util.readTemplate("module.xml")
                util.outFile(moduleXml, MessageFormat.format(template, ncCode), "gb2312", false)
                LocalFileSystem.getInstance().refreshAndFindFileByIoFile(metaInfDir)
            }
            if (wizardBindClasspath) {
                com.tanner.base.ProjectManager.getInstance().setModuleLibrary(project, createdModule)
            }
        } catch (e: Exception) {
            UapNotifications.warn(
                project, "模块初始化提示",
                "模块已创建，但初始化 UAP 配置或类路径时遇到问题：" + e.message
            )
        }
    }

    override fun setupRootModel(rootModel: ModifiableRootModel) {
        //设置jdk
        val compilerModuleExtension = rootModel.getModuleExtension(CompilerModuleExtension::class.java)
        compilerModuleExtension.isExcludeOutput = true
        val jdk = this.myJdk
        if (jdk != null) {
            rootModel.sdk = jdk
        } else {
            rootModel.inheritSdk()
        }
        //设置source目录
        val contentEntry = this.doAddContentEntry(rootModel)
        if (contentEntry != null) {
            for (path in this.getSourcePaths()) {
                val moduleLibraryPath = path.first
                val sourceRoot = LocalFileSystem.getInstance()
                    .refreshAndFindFileByPath(FileUtil.toSystemIndependentName(moduleLibraryPath))
                if (sourceRoot != null) {
                    contentEntry.addSourceFolder(sourceRoot, false, path.second)
                }
            }
        }
        //设置输出目录
        val compilerOutputPath = this.myCompilerOutputPath
        if (compilerOutputPath != null) {
            val canonicalPath: String = try {
                FileUtil.resolveShortWindowsName(compilerOutputPath)
            } catch (var11: IOException) {
                compilerOutputPath
            }
            compilerModuleExtension.setCompilerOutputPath(VfsUtilCore.pathToUrl(canonicalPath))
        } else {
            compilerModuleExtension.inheritCompilerOutputPath(true)
        }
        //设置依赖
        val libraries = this.libraries
        if (libraries != null) {
            for (library in libraries) {
                rootModel.addLibraryEntry(library)
            }
        }
    }

    fun getSourcePaths(): List<Pair<String, String>> {
        val sourcePaths = this.mySourcePaths
        if (sourcePaths == null) {
            val paths = ArrayList<Pair<String, String>>()
            val entryPath = this.contentEntryPath
            val path = entryPath + File.separator + "src"
            File(path).mkdirs()
            paths.add(Pair.create(path, ""))
            return paths
        } else {
            return sourcePaths
        }
    }

    fun setSourcePaths(sourcePaths: List<Pair<String, String>>?) {
        this.mySourcePaths = if (sourcePaths != null) ArrayList(sourcePaths) else null
    }

    fun addSourcePath(sourcePathInfo: Pair<String, String>) {
        val sourcePaths = this.mySourcePaths ?: ArrayList<Pair<String, String>>().also { this.mySourcePaths = it }
        sourcePaths.add(sourcePathInfo)
    }

    fun setLibraries(libraries: Array<Library>?) {
        this.libraries = libraries
    }

    fun setCompilerOutputPath(compilerOutputPath: String?) {
        this.myCompilerOutputPath = acceptParameter(compilerOutputPath)
    }

}
