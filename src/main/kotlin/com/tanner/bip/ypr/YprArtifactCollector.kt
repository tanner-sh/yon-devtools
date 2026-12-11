package com.tanner.bip.ypr

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.tanner.base.BusinessException
import com.tanner.base.YonDevToolsPaths
import com.tanner.bip.client.BipEndpointResolver
import com.tanner.bip.client.BipHttpClient
import com.tanner.bip.config.BipCredentialStore
import com.tanner.bip.config.BipProjectSettings
import com.tanner.bip.deps.BipFrontendDepsService
import com.tanner.bip.deps.BipFrontendProjectScanner
import com.tanner.bip.deps.BipMavenRunner
import com.tanner.bip.deps.BipMavenSettingsService
import com.tanner.bip.deps.BipProcessConsoleRunner
import com.tanner.bip.yms.YmsWorkspaceScanner
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.TreeSet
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

    const val LOCAL_YMS_APPS_DIR_REL: String = "setup/.yms-apps"
    private val FE_VERSION_TS_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    private val COMPACT_GSON = GsonBuilder().disableHtmlEscaping().serializeNulls().create()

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
        sqlModules: List<BipSqlModuleScanner.SqlScriptModule> = emptyList(),
        legacyV1Jar: Boolean = false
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
            stageSqlScriptModules(sqlModules, discDirectory, legacyV1Jar)
        }

        // 1. Sync explicit or default workspace raw script directory (preserving YPR top-level subdirs like 0270_iuap_metadata/)
        stageWorkspaceAndExternalScripts(workspaceRoot, discDirectory, scriptSourceDirectory, legacyV1Jar)

        // 2. Sync per-module database scripts if present
        backendModules.forEach { ms ->
            for (modDb in listOf(ms.rootParentPomDir.resolve("scripts/db"), ms.moduleDir.resolve("scripts/db"))) {
                if (modDb.isDirectory()) {
                    syncDatabaseScripts(modDb, discDirectory.resolve("scripts/db"))
                }
            }
            stageBackendModulePackageDbScripts(ms, discDirectory, legacyV1Jar)
        }

        // 3. Pre-fetch per-application YMS `[{"treeVo": ...}]` configs (`generate/ymsjson`, `onlyModule=true`)
        val allSelectedAppCodes = buildList {
            backendModules.forEach { add(it.moduleName) }
            frontendProjects.forEach { add(it.moduleCode.ifBlank { it.name }) }
            sqlModules.forEach { add(it.moduleCode) }
        }.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        prefetchDiscYmsJson(project, discDirectory, allSelectedAppCodes, indicator)

        purgeDsStoreFiles(discDirectory.resolve("package"))
        purgeDsStoreFiles(discDirectory.resolve("scripts"))
    }

    @JvmStatic
    fun stageBackendModulePackageDbScripts(
        ms: YmsWorkspaceScanner.YmsMicroserviceProject,
        discDirectory: Path,
        legacyV1Jar: Boolean
    ) {
        val pkgDbRoot = discDirectory.resolve("package").resolve(ms.moduleName).resolve("db")
        YonDevToolsPaths.deleteRecursivelyQuietly(pkgDbRoot)

        val moduleScriptsDir = listOf(
            ms.moduleDir.resolve("scripts"),
            ms.rootParentPomDir.resolve("scripts")
        ).firstOrNull {
            it.resolve("db/DBDescribe.xml").isRegularFile() || it.resolve("DBDescribe.xml").isRegularFile()
        } ?: return

        if (legacyV1Jar) {
            // v1 copies `package/<mod>/db/*` directly into `Application/<mod>/.../resources/db/*`
            val srcDbDir = if (moduleScriptsDir.resolve("db/DBDescribe.xml").isRegularFile()) {
                moduleScriptsDir.resolve("db")
            } else {
                moduleScriptsDir
            }
            syncDatabaseScripts(srcDbDir, pkgDbRoot)
        } else {
            // v2 copies `package/<mod>/db/<mod>/db/*` into `Application/<mod>/.../resources/db/*`
            val targetModDb = pkgDbRoot.resolve(ms.moduleName)
            if (moduleScriptsDir.resolve("db/DBDescribe.xml").isRegularFile()) {
                syncDatabaseScripts(moduleScriptsDir, targetModDb)
            } else {
                syncDatabaseScripts(moduleScriptsDir, targetModDb.resolve("db"))
            }
        }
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
     * Stages each `<pkgCode>-scripts` (`<service_type>sql</service_type>`) module according to the active YPR engine:
     * - **v2 (`legacyV1Jar == false`)**: official YonCode layout `package/<code >/module.xml` + `package/<code >/db/<code >/db/...`
     * - **v1 (`legacyV1Jar == true`)**: `package/<code >/<code >.zip` (containing `module.xml`, eliminating 4x
     *   `ZipException: zip END header not found` in `YPRUtils.queryModuleXmlPath`) + `package/<code >/db/...`
     *   (so `DBDescribe.xml` lands directly at `Application/<code >/.../resources/db/DBDescribe.xml`).
     */
    @JvmStatic
    @JvmOverloads
    fun stageSqlScriptModules(
        sqlModules: List<BipSqlModuleScanner.SqlScriptModule>,
        discDirectory: Path,
        legacyV1Jar: Boolean = false
    ): Int {
        var totalCopied = 0
        for (sqlMod in sqlModules) {
            val code = sqlMod.moduleCode.trim()
            if (code.isEmpty()) continue
            val pkgModDir = discDirectory.resolve("package").resolve(code)
            YonDevToolsPaths.deleteRecursivelyQuietly(pkgModDir)
            Files.createDirectories(pkgModDir)

            val srcScriptsSubDir = sqlMod.moduleDir.resolve("scripts")
            if (legacyV1Jar) {
                val targetDbDir = pkgModDir.resolve("db")
                Files.createDirectories(targetDbDir)
                totalCopied += when {
                    srcScriptsSubDir.resolve("db").isDirectory() ->
                        syncDatabaseScripts(srcScriptsSubDir.resolve("db"), targetDbDir)
                    sqlMod.moduleDir.resolve("db").isDirectory() ->
                        syncDatabaseScripts(sqlMod.moduleDir.resolve("db"), targetDbDir)
                    srcScriptsSubDir.isDirectory() ->
                        syncDatabaseScripts(srcScriptsSubDir, targetDbDir)
                    else -> 0
                }
            } else {
                val targetDbDir = pkgModDir.resolve("db").resolve(code)
                Files.createDirectories(targetDbDir)
                totalCopied += when {
                    srcScriptsSubDir.isDirectory() -> syncDatabaseScripts(srcScriptsSubDir, targetDbDir)
                    sqlMod.moduleDir.resolve("db").isDirectory() ->
                        syncDatabaseScripts(sqlMod.moduleDir.resolve("db"), targetDbDir.resolve("db"))
                    else -> 0
                }
            }

            val srcModuleXml = sqlMod.moduleDir.resolve("module.xml")
            val moduleXmlContent = if (srcModuleXml.isRegularFile()) {
                Files.readString(srcModuleXml, StandardCharsets.UTF_8)
            } else {
                val desc = sqlMod.description.ifBlank { code }
                """<?xml version="1.0" encoding="UTF-8"?>
<module name="$code" description="$desc">
  <service_type>sql</service_type>
</module>
"""
            }

            if (legacyV1Jar) {
                val sqlZip = pkgModDir.resolve("$code.zip")
                ZipOutputStream(Files.newOutputStream(sqlZip), StandardCharsets.UTF_8).use { zos ->
                    zos.putNextEntry(ZipEntry("module.xml"))
                    zos.write(moduleXmlContent.toByteArray(StandardCharsets.UTF_8))
                    zos.closeEntry()
                }
            } else {
                Files.writeString(pkgModDir.resolve("module.xml"), moduleXmlContent, StandardCharsets.UTF_8)
            }
        }
        return totalCopied
    }

    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun stageWorkspaceAndExternalScripts(
        workspaceRoot: Path,
        discDirectory: Path,
        scriptSourceDirectory: Path? = null,
        legacyV1Jar: Boolean = false
    ) {
        if (scriptSourceDirectory != null) {
            syncExternalScriptSourceToDisc(scriptSourceDirectory, discDirectory, workspaceRoot, legacyV1Jar)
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
    @JvmOverloads
    @Throws(BusinessException::class)
    fun syncExternalScriptSourceToDisc(
        scriptSourceDir: Path?,
        discDirectory: Path,
        workspaceRoot: Path? = null,
        legacyV1Jar: Boolean = false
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
            return stageSqlScriptModules(listOf(sqlMod), discDirectory, legacyV1Jar)
        }
        val targetScriptsDir = discDirectory.resolve("scripts").toAbsolutePath().normalize()
        if (normalizedSrc == targetScriptsDir || targetScriptsDir.startsWith(normalizedSrc)) {
            return 0
        }
        Files.createDirectories(targetScriptsDir)
        return syncDatabaseScripts(normalizedSrc, targetScriptsDir)
    }

    /**
     * Pre-fetches each application's YPR installer config tree (`[{"treeVo": ...}]`) from
     * `POST /iuap-yms-manage/confcenter/api/v2/config/generate/ymsjson` (`onlyModule = true`)
     * into `<discDirectory>/setup/.yms-apps/<appCode>.json`.
     *
     * Also deletes any legacy `setup/yms.json` (which was previously fetched from `config/new/file`) so
     * `iuap-ypr-ctl` v1 does not place an unsplit `yms.json` at `Product/.../resources/yms.json`.
     * Best-effort: never aborts offline builds if the server is unreachable.
     */
    @JvmStatic
    fun prefetchDiscYmsJson(
        project: Project,
        discDirectory: Path,
        applicationCodes: List<String>,
        indicator: ProgressIndicator? = null
    ): Path? {
        // Purge any stale legacy setup/yms.json from older plugin runs
        val staleRootYms = discDirectory.resolve(YprProductYamlModel.LOCAL_YMS_JSON_REL)
        if (staleRootYms.isRegularFile()) {
            runCatching { Files.deleteIfExists(staleRootYms) }
            runCatching {
                val cfg = YprProductYamlModel.loadDiscConfig(discDirectory)
                YprProductYamlModel.saveDiscConfig(discDirectory, cfg)
            }
        }

        val cleanCodes = applicationCodes.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanCodes.isEmpty()) return null

        val discCfg = runCatching { YprProductYamlModel.loadDiscConfig(discDirectory) }.getOrNull()
        val settings = BipProjectSettings.getInstance(project)
        settings.hydrateFromVsCodeIfMissing(project)

        val origin = discCfg?.ymsConfig?.ymsConsoleUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: settings.effectiveYmsCloudOrigin(project).ifBlank { settings.effectiveWorkbenchOrigin(project) }
        if (origin.isBlank()) return null

        val envCode = discCfg?.ymsConfig?.ymsConsoleEnv?.trim()?.takeIf { it.isNotEmpty() }
            ?: settings.state.envCode.ifBlank { "dev" }
        val ak = discCfg?.ymsConfig?.ymsConsoleAccessKey?.trim()?.takeIf { it.isNotEmpty() }
            ?: settings.state.accessKey.trim()
        val sk = discCfg?.ymsConfig?.ymsConsoleAccessSecret?.trim()?.takeIf { it.isNotEmpty() }
            ?: BipCredentialStore.getAccessSecret(project).trim()

        val candidates = BipEndpointResolver.buildYprGenerateYmsJsonCandidateUrls(origin)
        if (candidates.isEmpty()) return null

        val appsDir = discDirectory.resolve(LOCAL_YMS_APPS_DIR_REL)
        Files.createDirectories(appsDir)

        indicator?.text = "正在拉取平台微服务出盘配置 (generate/ymsjson)…"
        var anySaved = false
        for (appCode in cleanCodes) {
            val reqJson = buildGenerateYmsJsonRequestBody(listOf(appCode), envCode, onlyModule = true)
            val treeArrayJson = fetchSingleAppYmsTreeJson(project, candidates, origin, reqJson, ak, sk)
            if (!treeArrayJson.isNullOrBlank()) {
                Files.writeString(appsDir.resolve("$appCode.json"), treeArrayJson, StandardCharsets.UTF_8)
                anySaved = true
            }
        }
        return if (anySaved) appsDir else null
    }

    @JvmStatic
    fun buildGenerateYmsJsonRequestBody(
        groupCodes: List<String>,
        envCode: String,
        onlyModule: Boolean = true
    ): String {
        val payload = LinkedHashMap<String, Any?>()
        payload["exclusiveMiddleware"] = null
        payload["groupCodes"] = groupCodes
        payload["env"] = envCode.ifBlank { "dev" }
        payload["onlyModule"] = onlyModule
        return COMPACT_GSON.toJson(payload)
    }

    @JvmStatic
    fun extractYmsTreeDataArrayJson(rawResponse: String?): String? {
        val text = rawResponse?.trim().orEmpty()
        if (text.isEmpty()) return null
        return runCatching {
            val elem = JsonParser.parseString(text)
            when {
                elem.isJsonArray -> if (elem.asJsonArray.size() > 0) COMPACT_GSON.toJson(elem) else null
                elem.isJsonObject -> {
                    val data = elem.asJsonObject.get("data") ?: return@runCatching null
                    if (data.isJsonArray && data.asJsonArray.size() > 0) {
                        COMPACT_GSON.toJson(data)
                    } else {
                        null
                    }
                }
                else -> null
            }
        }.getOrNull()
    }

    private fun fetchSingleAppYmsTreeJson(
        project: Project,
        candidateUrls: List<String>,
        origin: String,
        requestJson: String,
        accessKey: String,
        accessSecret: String
    ): String? {
        if (accessKey.isNotEmpty() && accessSecret.isNotEmpty()) {
            for (url in candidateUrls) {
                val raw = runCatching {
                    BipHttpClient.postJsonWithAkSk(url, requestJson, accessKey, accessSecret)
                }.getOrNull()
                val extracted = extractYmsTreeDataArrayJson(raw)
                if (extracted != null) return extracted
            }
        }
        for (url in candidateUrls) {
            val resp = runCatching {
                BipHttpClient.postJsonBytesWithCookie(project, url, requestJson, origin)
            }.getOrNull()
            if (resp != null && resp.statusCode in 200..299) {
                val extracted = extractYmsTreeDataArrayJson(resp.bodyAsUtf8())
                if (extracted != null) return extracted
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
        val effectiveDomain = domainKey.trim().ifEmpty {
            if (cleanCode.startsWith("ynf-")) cleanCode else cleanCode.removeSuffix("-fe").ifEmpty { cleanCode }
        }
        val pkgJson = feDirectory.resolve("package.json")
        val isMdfProject = isYonyouBuildProduct || inferFrontendNginxMode(feDirectory, cleanCode) == "mdf"
        val moduleXmlBytes = resolveFrontendModuleXmlBytes(feDirectory, outputBuildDir, cleanCode, effectiveDomain)

        ZipOutputStream(Files.newOutputStream(zipPath), StandardCharsets.UTF_8).use { zos ->
            val addedEntries = HashSet<String>()

            fun ensureZipDir(dirPath: String) {
                val trimmed = dirPath.trim('/').replace('\\', '/')
                if (trimmed.isEmpty()) return
                val segments = trimmed.split('/')
                val acc = StringBuilder()
                for (seg in segments) {
                    if (seg.isEmpty()) continue
                    acc.append(seg).append('/')
                    val entryName = acc.toString()
                    if (addedEntries.add(entryName)) {
                        zos.putNextEntry(ZipEntry(entryName))
                        zos.closeEntry()
                    }
                }
            }

            fun putBytesEntry(entryPath: String, bytes: ByteArray) {
                val normalized = entryPath.trimStart('/').replace('\\', '/')
                if (normalized.isEmpty()) return
                val slashIdx = normalized.lastIndexOf('/')
                if (slashIdx > 0) {
                    ensureZipDir(normalized.substring(0, slashIdx))
                }
                if (addedEntries.add(normalized)) {
                    zos.putNextEntry(ZipEntry(normalized))
                    zos.write(bytes)
                    zos.closeEntry()
                }
            }

            fun putFileEntry(entryPath: String, file: Path) {
                val normalized = entryPath.trimStart('/').replace('\\', '/')
                if (normalized.isEmpty()) return
                val slashIdx = normalized.lastIndexOf('/')
                if (slashIdx > 0) {
                    ensureZipDir(normalized.substring(0, slashIdx))
                }
                if (addedEntries.add(normalized)) {
                    zos.putNextEntry(ZipEntry(normalized))
                    Files.copy(file, zos)
                    zos.closeEntry()
                }
            }

            if (isYonyouBuildProduct) {
                // Preserve `yonyoucloud-buildproduct` layout (<domainKey>/<ts>/..., <domainKey>/module.xml, <domainKey>/version/private_version.json)
                // with explicit directory entries so both v1 YPRUtils.queryModuleXmlPath and v2 parse `<domainKey>/module.xml` directly.
                val sortedDirs = TreeSet<String>()
                val sortedFiles = ArrayList<Pair<String, Path>>()
                Files.walkFileTree(outputBuildDir, object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (dir != outputBuildDir) {
                            val relDir = outputBuildDir.relativize(dir).toString().replace('\\', '/')
                            if (relDir.isNotEmpty()) sortedDirs.add(relDir)
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (file.fileName?.toString() != ".DS_Store") {
                            val rel = outputBuildDir.relativize(file).toString().replace('\\', '/')
                            if (rel.isNotEmpty()) sortedFiles.add(rel to file)
                        }
                        return FileVisitResult.CONTINUE
                    }
                })
                sortedDirs.forEach(::ensureZipDir)
                sortedFiles.sortedBy { it.first }.forEach { (rel, file) -> putFileEntry(rel, file) }
                putBytesEntry("$effectiveDomain/module.xml", moduleXmlBytes)
            } else {
                // Wrap dist/ or build/ (YNF / TNE / Web) in official `yonyoucloud-buildproduct` versioned hierarchy:
                // <root>/<yyyyMMdd-HHmmss>/* + package.json + module.xml + version.json
                // <root>/module.xml
                // <root>/version/private_version.json
                val versionTs = LocalDateTime.now().format(FE_VERSION_TS_FORMATTER)
                val versionObj = JsonObject().apply {
                    addProperty("version", versionTs)
                    addProperty("buildEnv", "")
                    addProperty("env", "")
                    addProperty("project", cleanCode)
                    addProperty("isMdf", isMdfProject)
                    addProperty("isCi", true)
                }
                val versionJsonBytes = COMPACT_GSON.toJson(versionObj).toByteArray(StandardCharsets.UTF_8)

                ensureZipDir(effectiveDomain)
                ensureZipDir("$effectiveDomain/$versionTs")

                val sortedFiles = ArrayList<Pair<String, Path>>()
                Files.walkFileTree(outputBuildDir, object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (file.fileName?.toString() != ".DS_Store") {
                            val rel = outputBuildDir.relativize(file).toString().replace('\\', '/')
                            if (rel.isNotEmpty()) sortedFiles.add(rel to file)
                        }
                        return FileVisitResult.CONTINUE
                    }
                })
                sortedFiles.sortedBy { it.first }.forEach { (rel, file) ->
                    putFileEntry("$effectiveDomain/$versionTs/$rel", file)
                }
                if (pkgJson.isRegularFile()) {
                    putFileEntry("$effectiveDomain/$versionTs/package.json", pkgJson)
                }
                putBytesEntry("$effectiveDomain/$versionTs/module.xml", moduleXmlBytes)
                putBytesEntry("$effectiveDomain/$versionTs/version.json", versionJsonBytes)
                putBytesEntry("$effectiveDomain/module.xml", moduleXmlBytes)
                ensureZipDir("$effectiveDomain/version")
                putBytesEntry("$effectiveDomain/version/private_version.json", versionJsonBytes)
            }
        }
        return zipPath
    }

    private fun resolveFrontendModuleXmlBytes(
        feDirectory: Path,
        outputBuildDir: Path,
        cleanCode: String,
        effectiveDomain: String
    ): ByteArray {
        val existingModuleXml = listOf(
            outputBuildDir.resolve(effectiveDomain).resolve("module.xml"),
            outputBuildDir.resolve("module.xml"),
            feDirectory.resolve("module.xml"),
            feDirectory.resolve("yonyoucloud-buildproduct").resolve(effectiveDomain).resolve("module.xml"),
            feDirectory.resolve("yonyoucloud-buildproduct/module.xml")
        ).firstOrNull { it.isRegularFile() }
        if (existingModuleXml != null) {
            return Files.readAllBytes(existingModuleXml)
        }
        val nginxMode = inferFrontendNginxMode(feDirectory, cleanCode)
        val syntheticXml = """<?xml version="1.0" encoding="utf-8"?>
<module name="$cleanCode" description="$cleanCode">
  <nginx_mode>$nginxMode</nginx_mode>
</module>
"""
        return syntheticXml.toByteArray(StandardCharsets.UTF_8)
    }

    private fun inferFrontendNginxMode(feDirectory: Path, cleanCode: String): String {
        if (cleanCode.startsWith("ynf-", ignoreCase = true)) {
            return "ucf"
        }
        val pkgJson = feDirectory.resolve("package.json")
        if (pkgJson.isRegularFile()) {
            val content = runCatching { Files.readString(pkgJson, StandardCharsets.UTF_8) }.getOrDefault("")
            if (content.contains("@mdf/")) return "mdf"
            if (content.contains("@tinper/next") || content.contains("\"ynf")) return "ucf"
        }
        return if (cleanCode.endsWith("-fe", ignoreCase = true) && feDirectory.resolve("build.js").isRegularFile()) {
            "mdf"
        } else {
            "ucf"
        }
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
