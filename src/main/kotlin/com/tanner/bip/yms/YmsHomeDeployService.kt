package com.tanner.bip.yms

import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.tanner.base.BusinessException
import com.tanner.bip.config.BipProjectSettings
import com.tanner.bip.deps.BipMavenRunner
import com.tanner.bip.deps.BipMavenSettingsService
import com.tanner.bip.deps.BipProcessConsoleRunner
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

object YmsHomeDeployService {

    const val LIBRARY_PROJECTS_LIST_FILE: String = ".libraryProjects.list"
    const val YMS_BOOTSTRAP_JAR: String = "yms.jar"
    private val YMS_SPECIFIC_CONFIG_FILES = listOf(
        "yonbip_config.json",
        "yms_middleware.json",
        "ip_node_mapping.json",
        ".ip_node_mapping.remote.json",
        "module_config.json"
    )
    private val SCOPED_YMS_HOME_RUNTIME_ENTRIES = setOf(
        YMS_BOOTSTRAP_JAR,
        LIBRARY_PROJECTS_LIST_FILE,
        "cacerts",
        "modules",
        "external",
        "workarea",
        "config",
        "logs",
        "temp",
        "tmp",
        "bin",
        "lib",
        "conf"
    )

    data class DeployedYmsModule(
        val name: String,
        val context: String,
        val deployedDir: Path
    )

    @JvmStatic
    fun scanDeployedModules(ymsHome: Path): List<DeployedYmsModule> {
        val modulesDir = ymsHome.resolve("modules")
        if (!modulesDir.isDirectory()) {
            return emptyList()
        }
        val result = mutableListOf<DeployedYmsModule>()
        Files.list(modulesDir).use { topDirs ->
            topDirs.filter { it.isDirectory() }.forEach { topDir ->
                Files.list(topDir).use { subDirs ->
                    subDirs.filter { it.isDirectory() }.forEach { fullModuleDir ->
                        val moduleXml = fullModuleDir
                            .resolve("WEB-INF")
                            .resolve("classes")
                            .resolve("iuap-yms-module")
                            .resolve("module.xml")
                        val parsed = YmsWorkspaceScanner.parseModuleXmlFile(moduleXml)
                        if (parsed != null) {
                            result.add(DeployedYmsModule(parsed.first, parsed.second, fullModuleDir))
                        }
                    }
                }
            }
        }
        return result.sortedBy { it.name }
    }

    @JvmStatic
    fun writeLibraryProjectsFile(
        ymsHome: Path,
        libraries: List<YmsWorkspaceScanner.SecondPartyLibraryProject>
    ): Path {
        Files.createDirectories(ymsHome)
        val target = ymsHome.resolve(LIBRARY_PROJECTS_LIST_FILE)
        val content = libraries.joinToString("\n") { it.moduleDir.toAbsolutePath().toString() }
            .let { if (it.isNotEmpty()) "$it\n" else "" }
        Files.writeString(target, content, StandardCharsets.UTF_8)
        return target
    }

    @JvmStatic
    fun syncSecondPartyJarsToYmsHome(
        ymsHome: Path,
        libraries: List<YmsWorkspaceScanner.SecondPartyLibraryProject>
    ) {
        val extLibDir = ymsHome.resolve("external").resolve("lib")
        if (!extLibDir.isDirectory()) {
            return
        }
        for (lib in libraries) {
            val jarName = "${lib.artifactId}-${lib.version}.jar"
            val builtJar = lib.moduleDir.resolve("target").resolve(jarName)
            val existingTarget = extLibDir.resolve(jarName)
            if (builtJar.isRegularFile() && existingTarget.isRegularFile()) {
                Files.copy(builtJar, existingTarget, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun deploySelectedModules(
        project: Project,
        selectedModuleNames: Set<String>,
        forceRedeployExisting: Boolean = false,
        indicator: ProgressIndicator? = null
    ): Path {
        val basePath = project.basePath ?: throw BusinessException("未找到工作区根目录")
        val workspaceRoot = Paths.get(basePath)
        val settings = BipProjectSettings.getInstance(project)
        val state = settings.state
        val ymsHome = settings.effectiveYmsHome(project)
        Files.createDirectories(ymsHome)

        val settingsXml = BipMavenSettingsService.ensureAndBindProjectMavenSettings(project, overwriteExisting = false)
        val scanResult = YmsWorkspaceScanner.scan(workspaceRoot)
        val libListFile = writeLibraryProjectsFile(ymsHome, scanResult.libraries)

        val alreadyDeployed = if (forceRedeployExisting) {
            emptySet()
        } else {
            scanDeployedModules(ymsHome).map { it.name }.toSet()
        }

        val workspaceSelected = scanResult.microservices.filter { it.moduleName in selectedModuleNames }
        val toDeploy = workspaceSelected.filter { it.moduleName !in alreadyDeployed }

        if (workspaceSelected.isEmpty() && !ymsHome.resolve(YMS_BOOTSTRAP_JAR).isRegularFile()) {
            val pluginVer = state.ymsModulePluginVersion.trim().ifEmpty { "8.3.1-SNAPSHOT" }
            indicator?.text = "正在从 Maven 仓库初始化 YMS Home ($pluginVer)…"
            val args = buildList {
                add("-U")
                add("com.yonyou.iuap:yms-module-maven-plugin:$pluginVer:build")
                add("-Dyms.dev.libProjectsFile=${libListFile.toAbsolutePath()}")
                add("-Dyms.workDirectory=${ymsHome.toAbsolutePath()}")
                add("-Dyms.dev.skipRun=true")
                add("-Dyms.dev=true")
                add("-Dyms.generateConfigFiles=true")
                if (state.ymsVersion.isNotBlank()) {
                    add("-Dyms.ymsHomeVersion=${state.ymsVersion.trim()}")
                }
            }
            val cmd = BipMavenRunner.buildMavenCommandLine(project, workspaceRoot, args, settingsXml)
            val output = BipProcessConsoleRunner.runCapturing(cmd, indicator, timeoutMs = 15 * 60 * 1000)
            if (output.exitCode != 0) {
                throw BusinessException("初始化 YMS Home 失败 (退出码 ${output.exitCode}):\n${tailOutput(output.stdout + "\n" + output.stderr)}")
            }
        } else {
            val installedParents = mutableSetOf<Path>()
            for (ms in toDeploy) {
                if (ms.rootParentPomDir != ms.moduleDir && installedParents.add(ms.rootParentPomDir)) {
                    indicator?.text = "正在编译安装父工程 (${ms.rootParentPomDir.fileName})…"
                    val parentCmd = BipMavenRunner.buildMavenCommandLine(
                        project = project,
                        workingDirectory = ms.rootParentPomDir,
                        arguments = listOf("-Dmaven.test.skip=true", "install"),
                        explicitSettingsXml = settingsXml
                    )
                    val parentOut = BipProcessConsoleRunner.runCapturing(parentCmd, indicator, timeoutMs = 15 * 60 * 1000)
                    if (parentOut.exitCode != 0) {
                        throw BusinessException("父工程编译失败 (${ms.rootParentPomDir.fileName}):\n${tailOutput(parentOut.stdout + "\n" + parentOut.stderr)}")
                    }
                }

                indicator?.text = "正在构建并部署本地微服务到 YMS Home: ${ms.moduleName}…"
                val deployArgs = buildList {
                    add("-U")
                    add("-Dmaven.test.skip=true")
                    add("package")
                    add("yms-module:dev")
                    add("-Dyms.dev.libProjectsFile=${libListFile.toAbsolutePath()}")
                    add("-Dyms.workDirectory=${ymsHome.toAbsolutePath()}")
                    add("-Dyms.dev.skipRun=true")
                    add("-Dyms.generateConfigFiles=true")
                    if (state.ymsVersion.isNotBlank()) {
                        add("-Dyms.ymsHomeVersion=${state.ymsVersion.trim()}")
                    }
                }
                val deployCmd = BipMavenRunner.buildMavenCommandLine(project, ms.moduleDir, deployArgs, settingsXml)
                val deployOut = BipProcessConsoleRunner.runCapturing(deployCmd, indicator, timeoutMs = 15 * 60 * 1000)
                if (deployOut.exitCode != 0) {
                    throw BusinessException("部署微服务 ${ms.moduleName} 失败:\n${tailOutput(deployOut.stdout + "\n" + deployOut.stderr)}")
                }
            }
        }

        syncSecondPartyJarsToYmsHome(ymsHome, scanResult.libraries)
        val ymsJar = ymsHome.resolve(YMS_BOOTSTRAP_JAR)
        if (!ymsJar.isRegularFile()) {
            throw BusinessException("部署完成后未找到 $ymsJar，请检查 Maven 仓库配置与工程 yms-module-maven-plugin 依赖")
        }
        return ymsHome
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun cleanYmsHome(project: Project, ymsHome: Path) {
        cleanYmsHomeDirectory(
            ymsHome = ymsHome,
            projectRoot = project.basePath?.takeIf { it.isNotBlank() }?.let { Paths.get(it) },
            userHome = System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
        )
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun cleanYmsHomeDirectory(
        ymsHome: Path,
        projectRoot: Path?,
        userHome: Path? = System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
    ) {
        if (!ymsHome.exists()) {
            return
        }
        val realTarget = ymsHome.toRealPath()
        val realProjectRoot = projectRoot?.let { if (it.exists()) it.toRealPath() else it.toAbsolutePath().normalize() }
        val realUserHome = userHome?.let { if (it.exists()) it.toRealPath() else it.toAbsolutePath().normalize() }

        if (realTarget.parent == null || realTarget.nameCount < 2) {
            throw BusinessException("拒绝清理系统顶层目录: $realTarget（请将 YMS Home 设置为独立的子目录如 yms-home）")
        }
        if (realProjectRoot != null && (realTarget == realProjectRoot || realProjectRoot.startsWith(realTarget))) {
            throw BusinessException("拒绝清理项目根目录或其上级目录: $realTarget（请将 YMS Home 设置为独立的子目录如 yms-home）")
        }
        if (realUserHome != null && (realTarget == realUserHome || realUserHome.startsWith(realTarget))) {
            throw BusinessException("拒绝清理用户主目录或其上级目录: $realTarget")
        }
        val hasSourceRepoMarkers = realTarget.resolve(".git").exists() ||
            realTarget.resolve(".idea").isDirectory() ||
            realTarget.resolve("pom.xml").isRegularFile() ||
            realTarget.resolve("src").isDirectory()
        if (hasSourceRepoMarkers) {
            throw BusinessException("检测到目标目录包含源码工程结构 (.git / .idea / pom.xml / src)，已拒绝清理: $realTarget")
        }

        val children = Files.list(realTarget).use { it.toList() }
        if (children.isEmpty()) {
            return
        }
        val hasSpecificYmsConfig = YMS_SPECIFIC_CONFIG_FILES.any {
            realTarget.resolve("config").resolve(it).isRegularFile()
        }
        val hasStrongYmsMarkers = realTarget.resolve(YMS_BOOTSTRAP_JAR).isRegularFile() ||
            realTarget.resolve(LIBRARY_PROJECTS_LIST_FILE).isRegularFile() ||
            realTarget.resolve("workarea").isDirectory() ||
            hasSpecificYmsConfig ||
            scanDeployedModules(realTarget).isNotEmpty()
        val isDedicatedYmsHomeDir = realTarget.fileName?.toString() == "yms-home" && (
            hasStrongYmsMarkers ||
                realTarget.resolve("modules").isDirectory() ||
                realTarget.resolve("cacerts").isRegularFile() ||
                realTarget.resolve("external").isDirectory()
            )
        if (!hasStrongYmsMarkers && !isDedicatedYmsHomeDir) {
            throw BusinessException("目标目录未检测到可靠的 YMS Home 特征文件 (如 yms.jar / .libraryProjects.list / workarea / yonbip_config.json)，为防止误删数据已中止清理: $realTarget")
        }

        // Scope cleanup strictly to known YMS runtime artifacts so unrelated user files are never deleted
        for (child in children) {
            val childName = child.fileName?.toString().orEmpty()
            if (childName in SCOPED_YMS_HOME_RUNTIME_ENTRIES) {
                deleteRecursively(child)
            }
        }
    }

    internal fun deleteRecursively(target: Path) {
        if (!target.exists()) return
        Files.walk(target)
            .sorted(Comparator.reverseOrder())
            .forEach { Files.deleteIfExists(it) }
    }

    private fun tailOutput(text: String, maxChars: Int = 800): String {
        val trimmed = text.trim()
        return if (trimmed.length <= maxChars) trimmed else "…" + trimmed.takeLast(maxChars)
    }
}
