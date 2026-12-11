package com.tanner.bip.ypr

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.tanner.base.BusinessException
import com.tanner.base.YonDevToolsPaths
import com.tanner.bip.client.BipEndpointResolver
import com.tanner.bip.client.BipHttpClient
import com.tanner.bip.config.BipProjectSettings
import com.tanner.bip.deps.BipFrontendDepsService
import com.tanner.bip.deps.BipFrontendProjectScanner
import com.tanner.bip.deps.BipMavenRunner
import com.tanner.bip.deps.BipMavenSettingsService
import com.tanner.bip.deps.BipProcessConsoleRunner
import com.tanner.bip.script.EngineScriptDownloader
import com.tanner.bip.yms.YmsWorkspaceScanner
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * Stages backend `*-module.war`, database `scripts/db/`, and frontend `<appCode>.zip` bundles
 * into `disks/<discName>/package/` and `disks/<discName>/scripts/`, then strips `.DS_Store` artifacts.
 */
object YprArtifactCollector {

    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun stageSelectedArtifacts(
        project: Project,
        discDirectory: Path,
        backendModules: List<YmsWorkspaceScanner.YmsMicroserviceProject>,
        frontendProjects: List<BipFrontendProjectScanner.FeProjectInfo>,
        workspaceRoot: Path,
        indicator: ProgressIndicator? = null,
        scriptSourceDirectory: Path? = null,
        sqlModules: List<BipSqlModuleScanner.SqlScriptModule> = emptyList()
    ) {
        Files.createDirectories(discDirectory.resolve("package"))
        Files.createDirectories(discDirectory.resolve("scripts"))

        if (backendModules.isNotEmpty()) {
            stageBackendModules(project, backendModules, discDirectory, indicator)
        }
        if (frontendProjects.isNotEmpty()) {
            stageFrontendProjects(project, frontendProjects, discDirectory, indicator)
        }
        if (sqlModules.isNotEmpty()) {
            indicator?.text = "正在归集引擎脚本模块 (${sqlModules.size} 项)…"
            stageSqlScriptModules(sqlModules, discDirectory)
        }

        // 1. Sync explicit or default workspace raw script directory (preserving YPR top-level subdirs like 0270_iuap_metadata/)
        stageWorkspaceAndExternalScripts(workspaceRoot, discDirectory, scriptSourceDirectory)

        // 2. Sync per-module database scripts if present
        backendModules.forEach { ms ->
            for (modDb in listOf(ms.rootParentPomDir.resolve("scripts/db"), ms.moduleDir.resolve("scripts/db"))) {
                if (modDb.isDirectory()) {
                    syncDatabaseScripts(modDb, discDirectory.resolve("scripts/db"))
                }
            }
            // Also stage per-module DB scripts under package/<moduleName>/db/<moduleName>/ (official YPR layout)
            val moduleScriptsDir = listOf(
                ms.moduleDir.resolve("scripts"),
                ms.rootParentPomDir.resolve("scripts")
            ).firstOrNull { it.resolve("db/DBDescribe.xml").isRegularFile() || it.resolve("DBDescribe.xml").isRegularFile() }
            if (moduleScriptsDir != null) {
                val targetModDb = discDirectory.resolve("package").resolve(ms.moduleName).resolve("db").resolve(ms.moduleName)
                syncDatabaseScripts(moduleScriptsDir, targetModDb)
            }
        }

        // Pre-fetch YMS config JSON into setup/yms.json so v1 iuap-ypr-ctl works against V5/V6 confcenter v2
        val backendNames = backendModules.map { it.moduleName }.distinct()
        prefetchDiscYmsJson(project, discDirectory, backendNames, indicator)

        purgeDsStoreFiles(discDirectory.resolve("package"))
        purgeDsStoreFiles(discDirectory.resolve("scripts"))
    }

    /**
     * Prunes previously staged module subdirectories under `<discDirectory>/package/` that are NOT selected
     * for the current build.
     *
     * Crucial for `iuap-ypr-ctl:1.0-SNAPSHOT` (`v1`), which ignores `--modules` and scans every subdirectory
     * in `package/`: leaving unchanged unselected modules in `package/` during a `QP_PATCH` build causes
     * `AppDiffUtil` to abort with `当前微服务和基线对比没有差异,不支持制作补丁`.
     */
    @JvmStatic
    @JvmOverloads
    fun pruneUnselectedPackageDirs(
        discDirectory: Path,
        selectedModuleCodes: Collection<String>,
        knownWorkspaceModuleCodes: Collection<String> = emptyList(),
        strictSelectedOnly: Boolean = false
    ): Int {
        val packageDir = discDirectory.resolve("package").toAbsolutePath().normalize()
        if (!packageDir.exists() || !packageDir.isDirectory()) {
            return 0
        }
        val selectedSet = selectedModuleCodes.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val knownSet = knownWorkspaceModuleCodes.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        var pruned = 0

        val children = runCatching {
            Files.list(packageDir).use { it.toList() }
        }.getOrDefault(emptyList())

        for (child in children) {
            val normalizedChild = child.toAbsolutePath().normalize()
            if (normalizedChild.parent != packageDir) continue
            val name = normalizedChild.fileName?.toString().orEmpty()
            if (name.isEmpty() || name.startsWith(".")) continue
            if (name in selectedSet) continue

            val shouldPrune = strictSelectedOnly || knownSet.isEmpty() || name in knownSet
            if (shouldPrune) {
                if (Files.isSymbolicLink(child)) {
                    if (Files.deleteIfExists(child)) pruned++
                } else if (child.isDirectory() || child.isRegularFile()) {
                    YonDevToolsPaths.deleteRecursivelyQuietly(normalizedChild)
                    pruned++
                }
            }
        }
        return pruned
    }

    /**
     * Aligned bit-for-bit with official YonCode (`Xoe` -> `kUe` + `RUe`):
     * Stages each `<pkgCode>-scripts` (`<service_type>sql</service_type>`) module into:
     * - `<discDirectory>/package/<moduleCode>/module.xml`
     * - `<discDirectory>/package/<moduleCode>/db/<moduleCode>/...` (copied from `<moduleDir>/scripts/`)
     */
    @JvmStatic
    fun stageSqlScriptModules(
        sqlModules: List<BipSqlModuleScanner.SqlScriptModule>,
        discDirectory: Path
    ): Int {
        var totalCopied = 0
        for (sqlMod in sqlModules) {
            val code = sqlMod.moduleCode.trim()
            if (code.isEmpty()) continue
            val pkgModDir = discDirectory.resolve("package").resolve(code)
            Files.createDirectories(pkgModDir)

            val targetDbDir = pkgModDir.resolve("db").resolve(code)
            YonDevToolsPaths.deleteRecursivelyQuietly(targetDbDir)
            Files.createDirectories(targetDbDir)

            val srcScriptsSubDir = sqlMod.moduleDir.resolve("scripts")
            totalCopied += when {
                srcScriptsSubDir.isDirectory() -> syncDatabaseScripts(srcScriptsSubDir, targetDbDir)
                sqlMod.moduleDir.resolve("db").isDirectory() ->
                    syncDatabaseScripts(sqlMod.moduleDir.resolve("db"), targetDbDir.resolve("db"))
                else -> 0
            }

            val srcModuleXml = sqlMod.moduleDir.resolve("module.xml")
            val destModuleXml = pkgModDir.resolve("module.xml")
            if (srcModuleXml.isRegularFile()) {
                Files.copy(srcModuleXml, destModuleXml, StandardCopyOption.REPLACE_EXISTING)
            } else {
                val desc = sqlMod.description.ifBlank { code }
                val synthetic = """<?xml version="1.0" encoding="UTF-8"?>
<module name="$code" description="$desc">
  <service_type>sql</service_type>
</module>
"""
                Files.writeString(destModuleXml, synthetic, StandardCharsets.UTF_8)
            }
        }
        return totalCopied
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun stageWorkspaceAndExternalScripts(
        workspaceRoot: Path,
        discDirectory: Path,
        scriptSourceDirectory: Path? = null
    ) {
        if (scriptSourceDirectory != null) {
            syncExternalScriptSourceToDisc(scriptSourceDirectory, discDirectory, workspaceRoot)
        } else {
            val rawScriptsDir = workspaceRoot.resolve("scripts")
            if (rawScriptsDir.isDirectory() && !BipSqlModuleScanner.isSqlScriptModuleDirectory(rawScriptsDir)) {
                syncDatabaseScripts(rawScriptsDir, discDirectory.resolve("scripts"))
            }
        }
        // Always include workspace root sql/ even when scripts/ is also present or auto-selected
        val rootSql = workspaceRoot.resolve("sql")
        if (rootSql.isDirectory()) {
            syncDatabaseScripts(rootSql, discDirectory.resolve("scripts/db"))
        }
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun syncExternalScriptSourceToDisc(
        scriptSourceDir: Path?,
        discDirectory: Path,
        workspaceRoot: Path? = null
    ): Int {
        if (scriptSourceDir == null) return 0
        val normalizedSrc = scriptSourceDir.toAbsolutePath().normalize()
        val normalizedRoot = workspaceRoot?.toAbsolutePath()?.normalize()
        if (normalizedRoot != null && normalizedSrc == normalizedRoot) {
            throw BusinessException("脚本源目录不能直接选择工程根目录 ($normalizedRoot)，请选择具体的 scripts 子目录")
        }
        if (!normalizedSrc.exists() || !normalizedSrc.isDirectory()) {
            return 0
        }
        // If pointed at an official `<pkgCode>-scripts` SQL module, stage it into `package/<moduleCode>/`
        BipSqlModuleScanner.detectSqlModuleAt(normalizedSrc)?.let { sqlMod ->
            return stageSqlScriptModules(listOf(sqlMod), discDirectory)
        }
        val targetScriptsDir = discDirectory.resolve("scripts").toAbsolutePath().normalize()
        if (normalizedSrc == targetScriptsDir || targetScriptsDir.startsWith(normalizedSrc)) {
            return 0
        }
        Files.createDirectories(targetScriptsDir)
        return syncDatabaseScripts(normalizedSrc, targetScriptsDir)
    }

    /**
     * Pre-fetches the merged YMS config center JSON (`yonbip_config.json`, `yms_middleware.json`, `module_config.json`)
     * into `<discDirectory>/setup/yms.json` and updates `application.properties` with `yms.config.path=...`.
     * Best-effort: never aborts offline builds if the server is unreachable.
     */
    @JvmStatic
    fun prefetchDiscYmsJson(
        project: Project,
        discDirectory: Path,
        backendModuleNames: List<String>,
        indicator: ProgressIndicator? = null
    ): Path? {
        if (backendModuleNames.isEmpty()) return null
        val settings = BipProjectSettings.getInstance(project)
        if (!settings.isPlatformConfigured(project)) return null
        val origin = settings.effectiveYmsCloudOrigin(project)
        val envCode = settings.state.envCode.ifBlank { "dev" }
        val candidates = BipEndpointResolver.buildYmsConfigPullCandidateUrls(origin, envCode, backendModuleNames)

        indicator?.text = "正在拉取平台 YMS 出盘配置 (setup/yms.json)…"
        for (url in candidates) {
            val raw = runCatching { BipHttpClient.getWithAkSk(project, url) }.getOrNull()
            if (raw != null && raw.trimStart().startsWith("{") && !raw.contains("\"error_message\"")) {
                val ymsJsonPath = discDirectory.resolve(YprProductYamlModel.LOCAL_YMS_JSON_REL)
                Files.createDirectories(ymsJsonPath.parent)
                Files.writeString(ymsJsonPath, raw, StandardCharsets.UTF_8)
                // Re-sync application.properties so yms.config.path points to setup/yms.json
                val cfg = YprProductYamlModel.loadDiscConfig(discDirectory)
                YprProductYamlModel.saveDiscConfig(discDirectory, cfg)
                return ymsJsonPath
            }
        }
        return null
    }

    @JvmStatic
    fun usesYmsSimplifyPlugin(moduleDir: Path): Boolean {
        val pom = moduleDir.resolve("pom.xml")
        if (!pom.isRegularFile()) return false
        return runCatching {
            Files.readString(pom, StandardCharsets.UTF_8).contains("yms-module-simplify-maven-plugin")
        }.getOrDefault(false)
    }

    private fun purgeExistingModuleWars(moduleDir: Path) {
        val targetDir = moduleDir.resolve("target")
        if (!targetDir.isDirectory()) return
        runCatching {
            Files.list(targetDir).use { stream ->
                stream.filter { it.isRegularFile() && it.fileName.toString().endsWith("-module.war") }
                    .toList()
                    .forEach { Files.deleteIfExists(it) }
            }
        }
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun stageBackendModules(
        project: Project,
        backendModules: List<YmsWorkspaceScanner.YmsMicroserviceProject>,
        discDirectory: Path,
        indicator: ProgressIndicator? = null
    ) {
        val settingsXml = BipMavenSettingsService.ensureAndBindProjectMavenSettings(project, overwriteExisting = false)
        val ymsVersion = BipProjectSettings.getInstance(project).state.ymsVersion.trim()

        // Clear stale *-module.war files before reactor install so freshly repackaged WARs can be reused directly
        backendModules.forEach { purgeExistingModuleWars(it.moduleDir) }

        val parentRoots = backendModules
            .map { it.rootParentPomDir }
            .distinct()
            .filter { parent -> backendModules.any { it.moduleDir != parent && it.rootParentPomDir == parent } }

        for (parentDir in parentRoots) {
            indicator?.text = "正在编译后端父工程依赖 (${parentDir.fileName})…"
            val installCmd = BipMavenRunner.buildMavenCommandLine(
                project = project,
                workingDirectory = parentDir,
                arguments = listOf("-Dmaven.test.skip=true", "install"),
                explicitSettingsXml = settingsXml
            )
            runProcessOrThrow("编译后端父工程 ${parentDir.fileName}", installCmd, indicator)
        }

        for ((index, ms) in backendModules.withIndex()) {
            val isSimplify = usesYmsSimplifyPlugin(ms.moduleDir)
            var warFile = if (isSimplify) findBuiltModuleWar(ms.moduleDir, ms.moduleName) else null

            if (warFile == null && isSimplify) {
                indicator?.text = "正在打包后端模块 (${index + 1}/${backendModules.size}): ${ms.moduleName}…"
                val fastPkgCmd = BipMavenRunner.buildMavenCommandLine(
                    project = project,
                    workingDirectory = ms.moduleDir,
                    arguments = listOf("-Dmaven.test.skip=true", "package"),
                    explicitSettingsXml = settingsXml
                )
                runProcessOrThrow("打包后端模块 ${ms.moduleName}", fastPkgCmd, indicator)
                warFile = findBuiltModuleWar(ms.moduleDir, ms.moduleName)
            }

            if (warFile == null) {
                indicator?.text = "正在构建后端制盘产物 (${index + 1}/${backendModules.size}): ${ms.moduleName}…"
                val buildArgs = buildList {
                    add("-U")
                    add("-Dmaven.test.skip=true")
                    add("-Dyms.generateConfigFiles=true")
                    if (ymsVersion.isNotEmpty()) {
                        add("-Dyms.ymsHomeVersion=$ymsVersion")
                    }
                    add("package")
                    add("yms-module:build")
                }
                val moduleCmd = BipMavenRunner.buildMavenCommandLine(
                    project = project,
                    workingDirectory = ms.moduleDir,
                    arguments = buildArgs,
                    explicitSettingsXml = settingsXml
                )
                runProcessOrThrow("打包后端模块 ${ms.moduleName}", moduleCmd, indicator)
                warFile = findBuiltModuleWar(ms.moduleDir, ms.moduleName)
            }

            val resolvedWar = warFile
                ?: throw BusinessException("模块 ${ms.moduleName} 构建完成但未在 target/ 下找到 *-module.war 产物")
            stageBackendWarFile(discDirectory, resolvedWar)
        }
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun stageFrontendProjects(
        project: Project,
        frontendProjects: List<BipFrontendProjectScanner.FeProjectInfo>,
        discDirectory: Path,
        indicator: ProgressIndicator? = null
    ) {
        val registryUrl = BipFrontendDepsService.resolveNpmRegistryPlan(project).primaryRegistry
        for ((index, fe) in frontendProjects.withIndex()) {
            val fePkgCode = fe.moduleCode.ifBlank { fe.name }
            indicator?.text = "正在构建前端工程 (${index + 1}/${frontendProjects.size}): $fePkgCode…"

            val buildCmd = when {
                "build" in fe.scripts -> BipFrontendDepsService.buildNpmScriptCommandLine(
                    feDirectory = fe.directory,
                    scriptName = "build",
                    project = project,
                    registryUrl = registryUrl
                )
                fe.directory.resolve("build.js").isRegularFile() ->
                    buildNodeBuildJsCommandLine(project, fe.directory, registryUrl)
                else -> throw BusinessException("前端工程 $fePkgCode 未定义 npm build 脚本且不存在 build.js")
            }
            runProcessOrThrow("构建前端工程 $fePkgCode", buildCmd, indicator)
            packageFrontendBuildOutput(fe.directory, fePkgCode, discDirectory, fe.domainKey)
        }
    }

    @JvmStatic
    fun stageBackendWarFile(discDirectory: Path, warFile: Path): Path {
        val fileName = warFile.fileName.toString()
        val moduleCode = fileName.removeSuffix("-module.war").removeSuffix(".war")
        val targetDir = discDirectory.resolve("package").resolve(moduleCode)
        Files.createDirectories(targetDir)
        val targetWar = targetDir.resolve(fileName)
        Files.copy(warFile, targetWar, StandardCopyOption.REPLACE_EXISTING)
        return targetWar
    }

    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun packageFrontendBuildOutput(
        feDirectory: Path,
        appCode: String,
        discDirectory: Path,
        domainKey: String = ""
    ): Path {
        val cleanCode = appCode.trim()
        if (cleanCode.isEmpty()) {
            throw BusinessException("前端应用编码不能为空")
        }
        val outputBuildDir = locateFrontendDistDir(feDirectory)
            ?: throw BusinessException("未在前端工程 $feDirectory 下找到构建输出目录 (dist / build / yonyoucloud-buildproduct)")

        val targetAppDir = discDirectory.resolve("package").resolve(cleanCode)
        Files.createDirectories(targetAppDir)
        val zipPath = targetAppDir.resolve("$cleanCode.zip")

        val isYonyouBuildProduct = outputBuildDir.fileName?.toString() == "yonyoucloud-buildproduct"
        val effectiveDomain = domainKey.trim().ifEmpty { cleanCode.removeSuffix("-fe") }

        ZipOutputStream(Files.newOutputStream(zipPath), StandardCharsets.UTF_8).use { zos ->
            val addedEntries = HashSet<String>()

            // 1. Add built static assets
            Files.walkFileTree(outputBuildDir, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (file.fileName?.toString() == ".DS_Store") {
                        return FileVisitResult.CONTINUE
                    }
                    val rel = outputBuildDir.relativize(file).toString().replace('\\', '/')
                    if (rel.isNotEmpty() && addedEntries.add(rel)) {
                        zos.putNextEntry(ZipEntry(rel))
                        Files.copy(file, zos)
                        zos.closeEntry()
                    }
                    return FileVisitResult.CONTINUE
                }
            })

            // 2. Ensure package.json at root if not a yonyoucloud-buildproduct bundle
            val pkgJson = feDirectory.resolve("package.json")
            if (!isYonyouBuildProduct && pkgJson.isRegularFile() && addedEntries.add("package.json")) {
                zos.putNextEntry(ZipEntry("package.json"))
                Files.copy(pkgJson, zos)
                zos.closeEntry()
            }

            // 3. Ensure module.xml at root (required by both v1 and v2 YPR ctl extractors)
            val existingModuleXml = listOf(
                outputBuildDir.resolve("module.xml"),
                outputBuildDir.resolve(effectiveDomain).resolve("module.xml"),
                feDirectory.resolve("module.xml"),
                feDirectory.resolve("yonyoucloud-buildproduct/module.xml")
            ).firstOrNull { it.isRegularFile() }

            if (addedEntries.add("module.xml")) {
                zos.putNextEntry(ZipEntry("module.xml"))
                if (existingModuleXml != null) {
                    Files.copy(existingModuleXml, zos)
                } else {
                    val syntheticXml = """<?xml version="1.0" encoding="UTF-8"?>
<module name="$cleanCode" context="/$cleanCode" type="fe"/>
"""
                    zos.write(syntheticXml.toByteArray(StandardCharsets.UTF_8))
                }
                zos.closeEntry()
            }
        }
        return zipPath
    }

    @JvmStatic
    fun syncDatabaseScripts(sourceDbDir: Path, targetScriptsDir: Path): Int {
        if (!sourceDbDir.exists() || !sourceDbDir.isDirectory()) {
            return 0
        }
        var copied = 0
        Files.walkFileTree(sourceDbDir, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (file.fileName?.toString() == ".DS_Store") {
                    return FileVisitResult.CONTINUE
                }
                val rel = sourceDbDir.relativize(file)
                val dest = targetScriptsDir.resolve(rel)
                Files.createDirectories(dest.parent)
                Files.copy(file, dest, StandardCopyOption.REPLACE_EXISTING)
                copied++
                return FileVisitResult.CONTINUE
            }
        })
        return copied
    }

    @JvmStatic
    fun purgeDsStoreFiles(rootDirectory: Path): Int {
        if (!rootDirectory.exists() || !rootDirectory.isDirectory()) {
            return 0
        }
        var deleted = 0
        Files.walkFileTree(rootDirectory, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (file.fileName?.toString() == ".DS_Store") {
                    if (Files.deleteIfExists(file)) {
                        deleted++
                    }
                }
                return FileVisitResult.CONTINUE
            }
        })
        return deleted
    }

    internal fun findBuiltModuleWar(moduleDir: Path, preferredModuleName: String): Path? {
        val targetDir = moduleDir.resolve("target")
        if (!targetDir.isDirectory()) return null
        val exact = targetDir.resolve("$preferredModuleName-module.war")
        if (exact.isRegularFile()) return exact
        return Files.list(targetDir).use { stream ->
            stream.filter { it.isRegularFile() && it.fileName.toString().endsWith("-module.war") }
                .findFirst()
                .orElse(null)
        }
    }

    private fun locateFrontendDistDir(feDir: Path): Path? {
        // Note: yonyoucloud-buildproduct (created by MDF build.js / ynpm-tool) must be zipped as root
        // so its internal `<domainKey>/module.xml` and `<domainKey>/version/private_version.json` layout is preserved.
        val candidates = listOf(
            feDir.resolve("yonyoucloud-buildproduct"),
            feDir.resolve("dist"),
            feDir.resolve("build")
        )
        return candidates.firstOrNull { it.isDirectory() && hasAnyRegularFile(it) }
    }

    private fun hasAnyRegularFile(dir: Path): Boolean {
        return runCatching {
            Files.walk(dir).use { stream -> stream.anyMatch { it.isRegularFile() } }
        }.getOrDefault(false)
    }

    private fun buildNodeBuildJsCommandLine(
        project: Project,
        feDir: Path,
        registryUrl: String? = null
    ): GeneralCommandLine {
        val configuredNodeDir = BipProjectSettings.getInstance(project).state.nodeBinDirectoryPath
        val nodeExe = BipFrontendDepsService.resolveNodeExecutable(configuredNodeDir)
        return BipFrontendDepsService.createIsolatedNodeCommandLine(
            executable = nodeExe,
            workingDir = feDir,
            args = listOf("build.js"),
            configuredNodeDir = configuredNodeDir,
            registryUrl = registryUrl
        )
    }

    private fun runProcessOrThrow(
        stepTitle: String,
        commandLine: GeneralCommandLine,
        indicator: ProgressIndicator?
    ) {
        val out = BipProcessConsoleRunner.runCapturing(commandLine, indicator, timeoutMs = 20 * 60 * 1000)
        if (out.exitCode != 0) {
            val tail = (out.stdoutLines + out.stderrLines).takeLast(25).joinToString("\n")
            throw BusinessException("$stepTitle 失败 (exit=${out.exitCode}):\n$tail")
        }
    }
}
