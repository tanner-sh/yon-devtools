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
    const val DEPLOYED_MODULES_MANIFEST_FILE: String = ".yon-devtools-deployed-modules.list"

    private val YMS_DEPLOYED_MODULE_ARTIFACTS = setOf(
        "WEB-INF",
        "META-INF",
        "static",
        "resources",
        "conf"
    )
    private val YMS_STRONG_CONFIG_FILES = listOf(
        "yonbip_config.json",
        "yms_middleware.json",
        "ip_node_mapping.json",
        ".ip_node_mapping.remote.json"
    )
    private val YMS_OWNED_CONFIG_FILES = setOf(
        "yonbip_config.json",
        "yms_middleware.json",
        "ip_node_mapping.json",
        ".ip_node_mapping.remote.json",
        ".ip_node_mapping.scope",
        ".yms_console_config.scope",
        ".yms_console_config.manifest",
        "module_config.json",
        "logback.xml",
        "logback-spring.xml"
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
        recordDeployedModulesManifest(ymsHome)
        return ymsHome
    }

    private fun recordDeployedModulesManifest(ymsHome: Path) {
        val modulesDir = ymsHome.resolve("modules")
        if (!modulesDir.isDirectory()) return
        val deployed = scanDeployedModules(ymsHome)
        if (deployed.isEmpty()) return
        val relPaths = deployed.mapNotNull { mod ->
            runCatching { modulesDir.relativize(mod.deployedDir).toString().replace('\\', '/') }
                .getOrNull()
                ?.takeIf { it.isNotBlank() && !it.startsWith("..") }
        }.distinct().sorted()
        if (relPaths.isNotEmpty()) {
            runCatching {
                Files.writeString(
                    modulesDir.resolve(DEPLOYED_MODULES_MANIFEST_FILE),
                    relPaths.joinToString("\n") + "\n",
                    StandardCharsets.UTF_8
                )
            }
        }
    }

    /**
     * Resolves active deployed modules matching [requestedModuleNames]:
     * - When [requestedModuleNames] is empty (explicit full scope), returns all [deployedModules].
     * - When [requestedModuleNames] is non-empty, strictly verifies EVERY requested module exists in [deployedModules]
     *   and fails fast listing missing modules instead of silently widening to all deployed modules.
     */
    @JvmStatic
    @Throws(BusinessException::class)
    fun resolveSelectedDeployedModules(
        deployedModules: List<DeployedYmsModule>,
        requestedModuleNames: Collection<String>
    ): List<DeployedYmsModule> {
        val requested = requestedModuleNames.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (requested.isEmpty()) {
            return deployedModules
        }
        val byName = deployedModules.associateBy { it.name }
        val missing = requested.filter { it !in byName }
        if (missing.isNotEmpty()) {
            val deployedDesc = if (deployedModules.isEmpty()) "无" else deployedModules.joinToString(", ") { it.name }
            throw BusinessException(
                "所选 YMS 模块在 YMS Home 中缺失（缺失: ${missing.joinToString(", ")}；当前已部署: $deployedDesc），已中止操作以避免扩大为全量模块，请先重新部署或更新模块选择"
            )
        }
        return requested.map { byName.getValue(it) }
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
        val configDir = realTarget.resolve("config")
        val configContained = isStrictlyContainedDirectory(realTarget, configDir)
        val hasYonbipCoreConfig = configContained && (
            isStrictlyContainedRegularFile(realTarget, configDir.resolve("yonbip_config.json")) ||
                (isStrictlyContainedRegularFile(realTarget, configDir.resolve("yms_middleware.json")) &&
                    (isStrictlyContainedRegularFile(realTarget, configDir.resolve("ip_node_mapping.json")) ||
                        isStrictlyContainedRegularFile(realTarget, configDir.resolve(".ip_node_mapping.remote.json"))))
            )
        val deployedYmsModules = if (isStrictlyContainedDirectory(realTarget, realTarget.resolve("modules"))) {
            scanDeployedModules(realTarget)
        } else {
            emptyList()
        }
        val hasBootstrapMarkers = isStrictlyContainedRegularFile(realTarget, realTarget.resolve(YMS_BOOTSTRAP_JAR)) ||
            isStrictlyContainedRegularFile(realTarget, realTarget.resolve(LIBRARY_PROJECTS_LIST_FILE)) ||
            deployedYmsModules.isNotEmpty()
        val hasStrongYmsMarkers = hasBootstrapMarkers || hasYonbipCoreConfig
        val isDedicatedYmsHomeDir = realTarget.fileName?.toString() == "yms-home" && (
            hasStrongYmsMarkers ||
                (configContained && YMS_STRONG_CONFIG_FILES.any { isStrictlyContainedRegularFile(realTarget, configDir.resolve(it)) }) ||
                isStrictlyContainedRegularFile(realTarget, realTarget.resolve("cacerts")) ||
                isStrictlyContainedDirectory(realTarget, realTarget.resolve("workarea")) ||
                isStrictlyContainedDirectory(realTarget, realTarget.resolve("external/lib"))
            )
        if (!hasStrongYmsMarkers && !isDedicatedYmsHomeDir) {
            throw BusinessException("目标目录未检测到可靠的 YMS Home 特征文件 (如 yms.jar / .libraryProjects.list / yonbip_config.json / iuap-yms-module)，为防止误删数据已中止清理: $realTarget")
        }

        // Verify ownership & full ancestor containment per artifact so intermediate symlinks/junctions (e.g. external -> /shared) never escape realTarget
        deleteFileIfStrictlyContained(realTarget, realTarget.resolve(YMS_BOOTSTRAP_JAR))
        deleteFileIfStrictlyContained(realTarget, realTarget.resolve(LIBRARY_PROJECTS_LIST_FILE))
        if (hasBootstrapMarkers || isDedicatedYmsHomeDir) {
            deleteFileIfStrictlyContained(realTarget, realTarget.resolve("cacerts"))
            val workareaDir = realTarget.resolve("workarea")
            if (isStrictlyContainedDirectory(realTarget, workareaDir)) {
                deleteRecursivelyContained(realTarget, workareaDir)
            }
            val externalLibDir = realTarget.resolve("external/lib")
            if (isStrictlyContainedDirectory(realTarget, externalLibDir)) {
                deleteRecursivelyContained(realTarget, externalLibDir)
                deleteDirectoryIfEmptyAndContained(realTarget, realTarget.resolve("external"))
            }
        }
        cleanOwnedYmsModulesDir(realTarget, realTarget.resolve("modules"))
        cleanOwnedYmsConfigDir(realTarget, configDir)
        cleanOwnedYmsLogsDir(realTarget, realTarget.resolve("logs"))
    }

    private fun isValidDeployedYmsModuleDir(realRoot: Path, moduleDir: Path): Boolean {
        val descriptor = moduleDir
            .resolve("WEB-INF")
            .resolve("classes")
            .resolve("iuap-yms-module")
            .resolve("module.xml")
        if (!isStrictlyContainedRegularFile(realRoot, descriptor)) {
            return false
        }
        return YmsWorkspaceScanner.parseModuleXmlFile(descriptor) != null
    }

    private fun cleanSingleOwnedYmsModuleDir(realRoot: Path, moduleDir: Path) {
        if (!isStrictlyContainedDirectory(realRoot, moduleDir)) return
        // Delete only known YMS web-module artifacts inside moduleDir so unrelated user files mixed in are preserved.
        for (artifactName in YMS_DEPLOYED_MODULE_ARTIFACTS) {
            val child = moduleDir.resolve(artifactName)
            if (isStrictlyContainedDirectory(realRoot, child)) {
                deleteRecursivelyContained(realRoot, child)
            } else if (isStrictlyContainedRegularFile(realRoot, child)) {
                Files.deleteIfExists(child)
            }
        }
        deleteDirectoryIfEmptyAndContained(realRoot, moduleDir)
    }

    private fun cleanOwnedYmsModulesDir(realRoot: Path, modulesDir: Path) {
        if (!isStrictlyContainedDirectory(realRoot, modulesDir)) return
        val manifestFile = modulesDir.resolve(DEPLOYED_MODULES_MANIFEST_FILE)
        val manifestRelPaths = if (isStrictlyContainedRegularFile(realRoot, manifestFile)) {
            runCatching {
                Files.readAllLines(manifestFile, StandardCharsets.UTF_8)
                    .map { it.trim().replace('\\', '/') }
                    .filter { it.isNotEmpty() && !it.startsWith("/") && !it.contains("..") }
                    .toSet()
            }.getOrDefault(emptySet())
        } else {
            emptySet()
        }

        // 1. Clean explicitly recorded manifest entries if they are still strictly contained valid YMS module dirs
        for (rel in manifestRelPaths) {
            val candidate = modulesDir.resolve(rel).normalize()
            if (candidate.startsWith(modulesDir) && isValidDeployedYmsModuleDir(realRoot, candidate)) {
                cleanSingleOwnedYmsModuleDir(realRoot, candidate)
            }
        }

        // 2. Scan 1st-level and 2nd-level directories for valid deployed YMS modules (exact same descriptor check as scanDeployedModules)
        Files.list(modulesDir).use { topDirs ->
            for (topDir in topDirs.toList()) {
                if (!isStrictlyContainedDirectory(realRoot, topDir)) continue
                if (isValidDeployedYmsModuleDir(realRoot, topDir)) {
                    cleanSingleOwnedYmsModuleDir(realRoot, topDir)
                    continue
                }
                Files.list(topDir).use { subDirs ->
                    for (sub in subDirs.toList()) {
                        if (isStrictlyContainedDirectory(realRoot, sub) && isValidDeployedYmsModuleDir(realRoot, sub)) {
                            cleanSingleOwnedYmsModuleDir(realRoot, sub)
                        }
                    }
                }
                deleteDirectoryIfEmptyAndContained(realRoot, topDir)
            }
        }
        deleteFileIfStrictlyContained(realRoot, manifestFile)
        deleteDirectoryIfEmptyAndContained(realRoot, modulesDir)
    }

    private fun cleanOwnedYmsConfigDir(realRoot: Path, configDir: Path) {
        if (!isStrictlyContainedDirectory(realRoot, configDir)) return
        val manifestFile = configDir.resolve(YmsConfigSyncService.CONSOLE_CONFIG_MANIFEST_FILE)
        val manifestOwnedFiles = if (isStrictlyContainedRegularFile(realRoot, manifestFile)) {
            runCatching {
                Files.readAllLines(manifestFile, java.nio.charset.StandardCharsets.UTF_8)
                    .map { it.trim() }
                    .filter { it.endsWith(".json") && !it.contains('/') && !it.contains('\\') && !it.contains("..") }
                    .toSet()
            }.getOrDefault(emptySet())
        } else {
            emptySet()
        }
        Files.list(configDir).use { files ->
            for (file in files.toList()) {
                if (!isStrictlyContainedRegularFile(realRoot, file)) continue
                val name = file.fileName?.toString().orEmpty()
                if (name in YMS_OWNED_CONFIG_FILES || name in manifestOwnedFiles) {
                    Files.deleteIfExists(file)
                }
            }
        }
        deleteDirectoryIfEmptyAndContained(realRoot, configDir)
    }

    private fun cleanOwnedYmsLogsDir(realRoot: Path, logsDir: Path) {
        if (!isStrictlyContainedDirectory(realRoot, logsDir)) return
        Files.list(logsDir).use { files ->
            for (file in files.toList()) {
                if (!isStrictlyContainedRegularFile(realRoot, file)) continue
                val name = file.fileName?.toString().orEmpty()
                if (name.startsWith("yms") || name.startsWith("remote-service-trace")) {
                    Files.deleteIfExists(file)
                }
            }
        }
        deleteDirectoryIfEmptyAndContained(realRoot, logsDir)
    }

    private fun deleteFileIfStrictlyContained(realRoot: Path, file: Path) {
        if (isStrictlyContainedRegularFile(realRoot, file)) {
            Files.deleteIfExists(file)
        }
    }

    private fun deleteDirectoryIfEmptyAndContained(realRoot: Path, dir: Path) {
        if (!isStrictlyContainedDirectory(realRoot, dir)) return
        val isEmpty = Files.list(dir).use { !it.findAny().isPresent }
        if (isEmpty) {
            Files.deleteIfExists(dir)
        }
    }

    /**
     * Verifies that every path component from [realRoot] down to [candidate] exists without following symlinks,
     * is not a symlink, and resolves (`toRealPath()`) strictly beneath [realRoot] (blocking intermediate symlinks and Windows junctions).
     */
    internal fun isStrictlyContainedDirectory(realRoot: Path, candidate: Path): Boolean {
        if (!verifyAllSegmentsNonSymlinkInsideRoot(realRoot, candidate)) return false
        if (!Files.isDirectory(candidate, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false
        val realCandidate = runCatching { candidate.toRealPath() }.getOrNull() ?: return false
        return realCandidate != realRoot && realCandidate.startsWith(realRoot)
    }

    internal fun isStrictlyContainedRegularFile(realRoot: Path, candidate: Path): Boolean {
        if (!verifyAllSegmentsNonSymlinkInsideRoot(realRoot, candidate)) return false
        if (!Files.isRegularFile(candidate, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false
        val realCandidate = runCatching { candidate.toRealPath() }.getOrNull() ?: return false
        return realCandidate != realRoot && realCandidate.startsWith(realRoot)
    }

    private fun verifyAllSegmentsNonSymlinkInsideRoot(realRoot: Path, candidate: Path): Boolean {
        val normRoot = realRoot.toAbsolutePath().normalize()
        val normCandidate = candidate.toAbsolutePath().normalize()
        if (normCandidate == normRoot || !normCandidate.startsWith(normRoot)) {
            return false
        }
        var current = normRoot
        for (segment in normRoot.relativize(normCandidate)) {
            current = current.resolve(segment)
            if (!Files.exists(current, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                return false
            }
            if (Files.isSymbolicLink(current)) {
                return false
            }
        }
        return true
    }

    private fun deleteRecursivelyContained(realRoot: Path, target: Path) {
        if (!isStrictlyContainedDirectory(realRoot, target)) return
        Files.walkFileTree(target, object : java.nio.file.SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                if (Files.isSymbolicLink(dir) || attrs.isOther) {
                    // Remove only the nested symlink/junction entry itself inside realRoot; never traverse into its target
                    if (dir.toAbsolutePath().normalize().startsWith(realRoot)) {
                        Files.deleteIfExists(dir)
                    }
                    return java.nio.file.FileVisitResult.SKIP_SUBTREE
                }
                val realDir = runCatching { dir.toRealPath() }.getOrNull()
                if (realDir == null || realDir == realRoot || !realDir.startsWith(realRoot)) {
                    return java.nio.file.FileVisitResult.SKIP_SUBTREE
                }
                return java.nio.file.FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                if (file.toAbsolutePath().normalize().startsWith(realRoot)) {
                    Files.deleteIfExists(file)
                }
                return java.nio.file.FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): java.nio.file.FileVisitResult {
                if (isStrictlyContainedDirectory(realRoot, dir)) {
                    Files.deleteIfExists(dir)
                }
                return java.nio.file.FileVisitResult.CONTINUE
            }
        })
    }

    internal fun deleteRecursively(target: Path) {
        if (!Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
        if (Files.isSymbolicLink(target)) {
            Files.deleteIfExists(target)
            return
        }
        val realRoot = runCatching { target.toRealPath().parent }.getOrNull() ?: return
        deleteRecursivelyContained(realRoot, target)
    }

    private fun tailOutput(text: String, maxChars: Int = 800): String {
        val trimmed = text.trim()
        return if (trimmed.length <= maxChars) trimmed else "…" + trimmed.takeLast(maxChars)
    }
}
