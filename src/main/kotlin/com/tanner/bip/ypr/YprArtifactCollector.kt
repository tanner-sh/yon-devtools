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
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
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
    const val YMS_CACHE_META_FILE_NAME: String = "_cache-meta.json"
    const val YPR_CTL_V1_ENGINE_APP_VERSION: String = "e35b7bf8"
    private val FE_VERSION_TS_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    private val COMPACT_GSON = GsonBuilder().disableHtmlEscaping().serializeNulls().create()
    private val activeDiscBuilds: MutableSet<Path> = ConcurrentHashMap.newKeySet()

    @JvmStatic
    fun tryAcquireDiscBuildLock(discDirectory: Path): Boolean {
        val norm = discDirectory.toAbsolutePath().normalize()
        return activeDiscBuilds.add(norm)
    }

    @JvmStatic
    fun releaseDiscBuildLock(discDirectory: Path) {
        val norm = discDirectory.toAbsolutePath().normalize()
        activeDiscBuilds.remove(norm)
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun requireSafeModuleCode(rawCode: String?): String {
        val clean = rawCode?.trim().orEmpty()
        if (!BipSqlModuleScanner.isValidSinglePathSegment(clean)) {
            throw BusinessException("非法的模块编码（必须为单个安全目录名，禁止包含路径分隔符或 '..'）: '$rawCode'")
        }
        return clean
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun resolveSafePackageModuleDir(discDirectory: Path, rawModuleCode: String): Path {
        val safeCode = requireSafeModuleCode(rawModuleCode)
        val packageRoot = discDirectory.toAbsolutePath().normalize().resolve("package").normalize()
        val resolved = packageRoot.resolve(safeCode).normalize()
        if (resolved.parent != packageRoot) {
            throw BusinessException("模块目录越界，已拒绝操作制盘目录外路径: $resolved")
        }
        return resolved
    }

    /**
     * Creates an isolated per-build staging copy of [sourceDiscDirectory] under `<workspaceRoot>/.yon-devtools/ypr-staging/`
     * (using fast hard-links with copy fallback for existing `package/`, `scripts/`, `products/`, and `setup/` inputs).
     *
     * `stagingDir/output/` is kept empty of `.tar.gz` archives by default (never hard-linking previous `.tar.gz` outputs,
     * which `iuap-ypr-ctl` could otherwise truncate in-place on a same-name rebuild failure/cancellation). When
     * [baselineProductSerialNum] is specified for `QP_PATCH`, the matching baseline product disc is materialized and
     * validated as an isolated exploded directory under `stagingDir/output/Product/<code_showVer_serial>/` (as required by
     * `iuap-ypr-ctl`'s `CtlPatchHandler`), aborting immediately with [BusinessException] if the baseline is missing or invalid.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun createIsolatedStagingDisc(
        workspaceRoot: Path,
        sourceDiscDirectory: Path,
        runtimeConfig: YprProductYamlModel.YprProductConfig,
        runtimeAccessSecret: String = "",
        baselineProductSerialNum: String = "",
        selectedModuleCodes: Collection<String> = emptyList(),
        legacyV1Jar: Boolean = false
    ): Path {
        val normSource = sourceDiscDirectory.toAbsolutePath().normalize()
        val discName = normSource.fileName?.toString().orEmpty().ifBlank { "disc" }
        val stagingParent = YonDevToolsPaths.ensureProjectWorkDir(workspaceRoot).resolve("ypr-staging")
        Files.createDirectories(stagingParent)
        val runTag = "${discName}-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}"
        val stagingDir = stagingParent.resolve(runTag).toAbsolutePath().normalize()
        Files.createDirectories(stagingDir)

        try {
            for (sub in listOf("package", "scripts", "products", "setup")) {
                val srcSub = normSource.resolve(sub)
                val dstSub = stagingDir.resolve(sub)
                if (srcSub.isDirectory()) {
                    linkOrCopyDirectoryTree(srcSub, dstSub, null)
                } else {
                    Files.createDirectories(dstSub)
                }
            }

            val dstOutput = stagingDir.resolve("output")
            Files.createDirectories(dstOutput)
            if (baselineProductSerialNum.isNotBlank()) {
                prepareQpBaselineInStaging(
                    sourceDiscDirectory = normSource,
                    stagingDiscDir = stagingDir,
                    runtimeConfig = runtimeConfig,
                    rawBaselineProductSerialNum = baselineProductSerialNum,
                    selectedModuleCodes = selectedModuleCodes,
                    legacyV1Jar = legacyV1Jar
                )
            }

            val cfgWithRuntimeSecret = runtimeConfig.deepCopy()
            if (runtimeAccessSecret.isNotBlank()) {
                cfgWithRuntimeSecret.ymsConfig.ymsConsoleAccessSecret = runtimeAccessSecret.trim()
            }
            YprProductYamlModel.saveDiscConfig(stagingDir, cfgWithRuntimeSecret, includeSecrets = true)
            if (legacyV1Jar) {
                YprProductYamlModel.writeLegacyApplicationProperties(
                    discDir = stagingDir,
                    config = cfgWithRuntimeSecret,
                    localYmsJsonPath = null,
                    includeSecrets = false
                )
            }
            return stagingDir
        } catch (t: Throwable) {
            YonDevToolsPaths.deleteRecursivelyQuietly(stagingDir)
            throw t
        }
    }

    internal data class BaselineInspection(
        val declaredDependencies: Map<String, String>,
        val presentAppFolders: Set<String>,
        val validAppVersionDirsByModule: Map<String, List<Path>>
    )

    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    internal fun prepareQpBaselineInStaging(
        sourceDiscDirectory: Path,
        stagingDiscDir: Path,
        runtimeConfig: YprProductYamlModel.YprProductConfig,
        rawBaselineProductSerialNum: String,
        selectedModuleCodes: Collection<String> = emptyList(),
        legacyV1Jar: Boolean = false
    ): Path {
        val normalizedSerial = YprProductYamlModel.normalizeBaselineSerialNum(
            rawBaselineProductSerialNum,
            runtimeConfig.showVersion
        )
        if (normalizedSerial.isEmpty()) {
            throw BusinessException("构建紧急 / QP 补丁包时必须提供有效的基线产品序列号: '$rawBaselineProductSerialNum'")
        }
        val safeCode = YprDiscArchiveNormalizer.requireSafeArchiveSegment(runtimeConfig.code, "产品编码 (productCode)")
        val safeShowVer = YprDiscArchiveNormalizer.requireSafeArchiveSegment(runtimeConfig.showVersion, "展示版本 (showVersion)")
        val safeSerial = YprDiscArchiveNormalizer.requireSafeArchiveSegment(
            normalizedSerial,
            "基线产品序列号 (baselineProductSerialNum)"
        )

        val srcOutput = sourceDiscDirectory.toAbsolutePath().normalize().resolve("output")
        val srcProductOutput = srcOutput.resolve("Product")
        val targetProductOutput = stagingDiscDir.toAbsolutePath().normalize().resolve("output").resolve("Product")
        Files.createDirectories(targetProductOutput)

        // iuap-ypr-ctl-v2 reads `<disc>/output/Product/<code_showVer_serial>/Application/<mod>/<declaredVersion>`;
        // if missing, it silently falls back to UpdateTypeEnums.ADD!
        val underscorePkgName = "${safeCode}_${safeShowVer}_${safeSerial}"
        val dotPkgName = "${safeCode}_${safeShowVer}.${safeSerial}"
        val targetExplodedDir = targetProductOutput.resolve(underscorePkgName)

        val candidateExplodedDirs = listOf(
            srcProductOutput.resolve(underscorePkgName),
            srcProductOutput.resolve(dotPkgName),
            srcOutput.resolve(underscorePkgName),
            srcOutput.resolve(dotPkgName)
        ).distinct()

        val existingCandidateDirs = candidateExplodedDirs.filter { it.isDirectory() }
        var lastExplodedValidationError: BusinessException? = null
        val matchedExplodedDir = existingCandidateDirs.firstOrNull { candidate ->
            try {
                inspectAndValidateProductBaselineDir(candidate, safeCode, safeShowVer, safeSerial)
                true
            } catch (e: BusinessException) {
                lastExplodedValidationError = e
                false
            }
        }

        if (matchedExplodedDir != null) {
            copyDirectoryTree(matchedExplodedDir, targetExplodedDir)
        } else {
            val matchedArchive = locateBaselineProductArchive(
                srcOutput = srcOutput,
                srcProductOutput = srcProductOutput,
                safeCode = safeCode,
                underscorePkgName = underscorePkgName,
                dotPkgName = dotPkgName,
                safeSerial = safeSerial
            )
            if (matchedArchive == null) {
                lastExplodedValidationError?.let { throw it }
                throw BusinessException(
                    "未在 $srcOutput 下找到序列号为 '$safeSerial' 的基线产品盘（需存在 output/Product/$underscorePkgName[.tar.gz] 或 $dotPkgName.tar.gz）；" +
                        "为防止制盘引擎跳过差异比较并退化为全量应用构建，已中止 QP 补丁制盘"
                )
            }

            val tmpExtractDir = Files.createTempDirectory(targetProductOutput, ".qp-baseline-")
            try {
                try {
                    YprDiscArchiveNormalizer.extractTarGzToDirectory(matchedArchive, tmpExtractDir)
                } catch (e: Exception) {
                    throw BusinessException("解压基线产品盘归档失败 (${matchedArchive.fileName}): ${e.message}", e)
                }
                val topChildren = Files.list(tmpExtractDir).use { stream ->
                    stream.filter { it.fileName?.toString() != ".DS_Store" }.toList()
                }
                val extractedRoot = if (topChildren.size == 1 && topChildren[0].isDirectory()) {
                    topChildren[0]
                } else {
                    tmpExtractDir
                }
                inspectAndValidateProductBaselineDir(
                    dir = extractedRoot,
                    expectedCode = safeCode,
                    expectedShowVer = safeShowVer,
                    expectedSerial = safeSerial,
                    sourceLabel = matchedArchive.fileName.toString()
                )
                YonDevToolsPaths.deleteRecursivelyQuietly(targetExplodedDir)
                try {
                    Files.move(extractedRoot, targetExplodedDir, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: Exception) {
                    copyDirectoryTree(extractedRoot, targetExplodedDir)
                }
            } finally {
                YonDevToolsPaths.deleteRecursivelyQuietly(tmpExtractDir)
            }
        }

        val inspection = inspectAndValidateProductBaselineDir(
            dir = targetExplodedDir,
            expectedCode = safeCode,
            expectedShowVer = safeShowVer,
            expectedSerial = safeSerial,
            sourceLabel = targetExplodedDir.fileName.toString()
        )
        bridgeAndVerifyEngineApplicationPaths(
            baselineExplodedDir = targetExplodedDir,
            inspection = inspection,
            selectedModuleCodes = selectedModuleCodes,
            legacyV1Jar = legacyV1Jar
        )

        if (YprProductYamlModel.isAfter2605(safeShowVer)) {
            val dotExplodedDir = targetProductOutput.resolve(dotPkgName)
            if (!dotExplodedDir.exists()) {
                linkOrCopyDirectoryTree(targetExplodedDir, dotExplodedDir, null)
            }
        }
        return targetExplodedDir
    }

    private fun locateBaselineProductArchive(
        srcOutput: Path,
        srcProductOutput: Path,
        safeCode: String,
        underscorePkgName: String,
        dotPkgName: String,
        safeSerial: String
    ): Path? {
        val exactCandidates = listOf(
            srcProductOutput.resolve("$underscorePkgName.tar.gz"),
            srcProductOutput.resolve("$dotPkgName.tar.gz"),
            srcOutput.resolve("$underscorePkgName.tar.gz"),
            srcOutput.resolve("$dotPkgName.tar.gz")
        )
        exactCandidates.firstOrNull { it.isRegularFile() }?.let { return it }

        val codePrefixes = listOf("${safeCode}_", "${safeCode}-")
        val serialSuffixes = listOf("_${safeSerial}.tar.gz", ".${safeSerial}.tar.gz", "-${safeSerial}.tar.gz")
        for (dir in listOf(srcProductOutput, srcOutput)) {
            if (!dir.isDirectory()) continue
            val fallback = Files.list(dir).use { stream ->
                stream.filter { file ->
                    val name = file.fileName?.toString().orEmpty()
                    file.isRegularFile() &&
                        codePrefixes.any { name.startsWith(it) } &&
                        serialSuffixes.any { name.endsWith(it) }
                }.toList()
            }.maxByOrNull { file ->
                runCatching { Files.getLastModifiedTime(file).toMillis() }.getOrDefault(0L)
            }
            if (fallback != null) return fallback
        }
        return null
    }

    @Throws(BusinessException::class)
    internal fun inspectAndValidateProductBaselineDir(
        dir: Path,
        expectedCode: String,
        expectedShowVer: String,
        expectedSerial: String,
        sourceLabel: String = dir.fileName?.toString().orEmpty()
    ): BaselineInspection {
        if (!dir.isDirectory()) {
            throw BusinessException("基线产品盘目录不存在: $dir")
        }
        if (dir.resolve("Patch").isDirectory() && !dir.resolve("Product").isDirectory()) {
            throw BusinessException("基线归档 ($sourceLabel) 是 Patch 补丁包而非 Product 产品盘，不能用作 QP 差异基线")
        }
        val productDir = dir.resolve("Product")
        val appDir = dir.resolve("Application")
        if (!productDir.isDirectory() || !appDir.isDirectory()) {
            throw BusinessException("基线产品盘 ($sourceLabel) 缺少必要的 Product 或 Application 目录")
        }

        val productYprXml = YprDiscArchiveNormalizer.findSingleYprXmlUnder(productDir)
            ?: throw BusinessException("基线产品盘 ($sourceLabel) 的 Product 目录下未找到 ypr.xml 元数据文件")
        val productDoc = try {
            YprDiscArchiveNormalizer.parseXml(productYprXml)
        } catch (e: Exception) {
            throw BusinessException("解析基线产品盘 ($sourceLabel) Product ypr.xml 失败: ${e.message}", e)
        }
        val root = productDoc.documentElement
            ?: throw BusinessException("基线产品盘 ($sourceLabel) Product ypr.xml 缺少根节点")

        val xmlType = YprDiscArchiveNormalizer.childText(root, "type")
        if (xmlType.isNotBlank() && !xmlType.equals("Product", ignoreCase = true)) {
            throw BusinessException("基线 ($sourceLabel) ypr.xml 类型为 '$xmlType'（必须为 Product）")
        }
        val xmlCode = YprDiscArchiveNormalizer.childText(root, "code")
        if (xmlCode.isBlank() || xmlCode != expectedCode) {
            throw BusinessException("基线产品盘 ($sourceLabel) 的产品编码 '$xmlCode' 与当前产品编码 '$expectedCode' 不一致")
        }
        val xmlShowVer = YprDiscArchiveNormalizer.childText(root, "showVersion")
        if (xmlShowVer.isNotBlank() && xmlShowVer != expectedShowVer) {
            throw BusinessException("基线产品盘 ($sourceLabel) 的展示版本 '$xmlShowVer' 与当前展示版本 '$expectedShowVer' 不一致")
        }
        val xmlSerial = YprDiscArchiveNormalizer.childText(root, "serialNum")
        if (xmlSerial.isNotBlank()) {
            val normXmlSerial = YprProductYamlModel.normalizeBaselineSerialNum(xmlSerial, expectedShowVer)
            if (normXmlSerial != expectedSerial) {
                throw BusinessException("基线产品盘 ($sourceLabel) 的序列号 '$xmlSerial' 与指定基线序列号 '$expectedSerial' 不一致")
            }
        }

        val declaredDeps = LinkedHashMap<String, String>()
        val depNodes = root.getElementsByTagName("dependency")
        for (i in 0 until depNodes.length) {
            val depEl = depNodes.item(i) as? org.w3c.dom.Element ?: continue
            val depCode = YprDiscArchiveNormalizer.childText(depEl, "code")
            if (depCode.isNotEmpty() && BipSqlModuleScanner.isValidSinglePathSegment(depCode)) {
                val depVer = YprDiscArchiveNormalizer.childText(depEl, "version")
                declaredDeps.putIfAbsent(depCode, depVer)
            }
        }
        val indexDir = productDir.resolve(".index")
        if (indexDir.isDirectory()) {
            runCatching {
                Files.list(indexDir).use { files ->
                    files.filter { it.isRegularFile() && it.fileName.toString().endsWith(".json") }.forEach { idxJson ->
                        val obj = JsonParser.parseString(Files.readString(idxJson, StandardCharsets.UTF_8)).asJsonObject
                        val apps = obj.getAsJsonArray("applications") ?: obj.getAsJsonArray("dependencies")
                        apps?.forEach { elem ->
                            val item = elem.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
                            val c = item.get("code")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
                            val v = item.get("version")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
                            if (c.isNotEmpty() && BipSqlModuleScanner.isValidSinglePathSegment(c)) {
                                declaredDeps.putIfAbsent(c, v)
                            }
                        }
                    }
                }
            }
        }

        val presentAppFolders = LinkedHashSet<String>()
        val validAppVersionDirsByModule = LinkedHashMap<String, List<Path>>()
        Files.list(appDir).use { modStream ->
            for (modPath in modStream.filter { it.isDirectory() }.toList()) {
                val modCode = modPath.fileName?.toString().orEmpty()
                if (!BipSqlModuleScanner.isValidSinglePathSegment(modCode) || modCode.startsWith(".")) continue
                presentAppFolders.add(modCode)
                val validVerDirs = Files.list(modPath).use { verStream ->
                    verStream.filter { verDir ->
                        verDir.isDirectory() &&
                            BipSqlModuleScanner.isValidSinglePathSegment(verDir.fileName?.toString().orEmpty()) &&
                            isEngineReadableAppVersionDir(verDir, modCode)
                    }.toList()
                }
                if (validVerDirs.isNotEmpty()) {
                    validAppVersionDirsByModule[modCode] = validVerDirs
                }
            }
        }

        if (validAppVersionDirsByModule.isEmpty()) {
            throw BusinessException("基线产品盘 ($sourceLabel) 的 Application 目录下没有任何包含有效 ypr.xml 与 resources/ 的应用基线")
        }

        val brokenDeclaredModules = (declaredDeps.keys + presentAppFolders)
            .filter { it !in validAppVersionDirsByModule }
        if (brokenDeclaredModules.isNotEmpty()) {
            throw BusinessException(
                "基线产品盘 ($sourceLabel) 中已有模块 [${brokenDeclaredModules.joinToString(", ")}] 缺少有效的应用基线目录 (Application/<模块>/<版本>/**/ypr.xml 及 resources/)，已中止 QP 补丁制盘"
            )
        }

        return BaselineInspection(
            declaredDependencies = declaredDeps,
            presentAppFolders = presentAppFolders,
            validAppVersionDirsByModule = validAppVersionDirsByModule
        )
    }

    /**
     * Ensures every baseline module is accessible at `Application/<module>/<declaredVersion>`
     * (and also `Application/<module>/e35b7bf8` when running `iuap-ypr-ctl:1.0-SNAPSHOT`),
     * then verifies that every selected existing module passes the engine's exact lookup path check.
     */
    @Throws(BusinessException::class)
    private fun bridgeAndVerifyEngineApplicationPaths(
        baselineExplodedDir: Path,
        inspection: BaselineInspection,
        selectedModuleCodes: Collection<String>,
        legacyV1Jar: Boolean = false
    ) {
        val appRoot = baselineExplodedDir.resolve("Application")
        for ((modCode, validVerDirs) in inspection.validAppVersionDirsByModule) {
            val preferredSource = if (legacyV1Jar) {
                validVerDirs.firstOrNull {
                    it.fileName?.toString() == YPR_CTL_V1_ENGINE_APP_VERSION
                } ?: validVerDirs.first()
            } else {
                validVerDirs.first()
            }
            if (legacyV1Jar) {
                val v1EngineDir = appRoot.resolve(modCode).resolve(YPR_CTL_V1_ENGINE_APP_VERSION)
                if (!v1EngineDir.exists()) {
                    linkOrCopyDirectoryTree(preferredSource, v1EngineDir, null)
                }
            }
            val declaredVer = inspection.declaredDependencies[modCode]?.trim().orEmpty()
            if (declaredVer.isNotEmpty() && BipSqlModuleScanner.isValidSinglePathSegment(declaredVer)) {
                val declaredVerDir = appRoot.resolve(modCode).resolve(declaredVer)
                if (!declaredVerDir.exists()) {
                    linkOrCopyDirectoryTree(preferredSource, declaredVerDir, null)
                }
            }
        }

        val existingModuleSet = inspection.declaredDependencies.keys + inspection.presentAppFolders
        val modulesToVerify = selectedModuleCodes
            .map { it.trim() }
            .filter { it.isNotEmpty() && it in existingModuleSet }
            .ifEmpty { existingModuleSet.toList() }

        for (modCode in modulesToVerify) {
            if (legacyV1Jar) {
                val v1LookupDir = appRoot.resolve(modCode).resolve(YPR_CTL_V1_ENGINE_APP_VERSION)
                if (!isEngineReadableAppVersionDir(v1LookupDir, modCode)) {
                    throw BusinessException(
                        "所选已有模块 '$modCode' 在暂存基线路径 ($v1LookupDir) 下未通过引擎读取校验，为避免退化为全量应用制品已中止构建"
                    )
                }
            }
            val declaredVer = inspection.declaredDependencies[modCode]?.trim().orEmpty()
            if (declaredVer.isNotEmpty() && BipSqlModuleScanner.isValidSinglePathSegment(declaredVer)) {
                val declaredLookupDir = appRoot.resolve(modCode).resolve(declaredVer)
                if (!isEngineReadableAppVersionDir(declaredLookupDir, modCode)) {
                    throw BusinessException(
                        "所选已有模块 '$modCode' 在暂存基线路径 ($declaredLookupDir) 下未通过引擎读取校验，为避免退化为全量应用制品已中止构建"
                    )
                }
            } else if (!legacyV1Jar) {
                val validVerDirs = inspection.validAppVersionDirsByModule[modCode].orEmpty()
                if (validVerDirs.none { isEngineReadableAppVersionDir(it, modCode) }) {
                    throw BusinessException(
                        "所选已有模块 '$modCode' 在暂存基线目录下未找到有效的 Application 版本目录，为避免退化为全量应用制品已中止构建"
                    )
                }
            }
        }
    }

    /**
     * Mirrors `AbstractYPRLocalHandler.copyBaseApplication` (`FileUtil.getFilePath(baseDir, 3, "ypr.xml")`):
     * verifies a readable `ypr.xml` exists within depth <= 3 of [appVersionDir], matches [expectedModuleCode],
     * and has a non-empty sibling `resources/` directory.
     */
    internal fun isEngineReadableAppVersionDir(appVersionDir: Path, expectedModuleCode: String): Boolean {
        if (!appVersionDir.isDirectory()) return false
        val yprXmlCandidates = runCatching {
            Files.walk(appVersionDir, 3).use { stream ->
                stream.filter { it.isRegularFile() && it.fileName?.toString() == "ypr.xml" }.toList()
            }
        }.getOrDefault(emptyList())
        if (yprXmlCandidates.isEmpty()) return false

        return yprXmlCandidates.any { xmlPath ->
            val doc = runCatching { YprDiscArchiveNormalizer.parseXml(xmlPath) }.getOrNull() ?: return@any false
            val root = doc.documentElement ?: return@any false
            val xmlType = YprDiscArchiveNormalizer.childText(root, "type")
            if (xmlType.isNotBlank() && !xmlType.equals("Application", ignoreCase = true)) {
                return@any false
            }
            val xmlCode = YprDiscArchiveNormalizer.childText(root, "code")
            if (xmlCode.isNotBlank() && xmlCode != expectedModuleCode) {
                return@any false
            }
            val resourcesDir = xmlPath.parent?.resolve("resources") ?: return@any false
            resourcesDir.isDirectory() && hasAnyValidFrontendPayloadFile(resourcesDir)
        }
    }

    internal data class StagedReplacement(
        val stagedTmp: Path,
        val target: Path,
        val isDirectory: Boolean
    )

    private data class CommittedReplacement(
        val target: Path,
        val backup: Path?,
        val isDirectory: Boolean
    )

    internal interface BatchFsOps {
        fun move(source: Path, target: Path)
        fun deleteTree(target: Path): Boolean

        companion object {
            val DEFAULT: BatchFsOps = object : BatchFsOps {
                override fun move(source: Path, target: Path) {
                    Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
                }

                override fun deleteTree(target: Path): Boolean {
                    if (!Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return true
                    if (Files.isDirectory(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        YonDevToolsPaths.deleteRecursivelyQuietly(target)
                    } else {
                        Files.deleteIfExists(target)
                    }
                    return !Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                }
            }
        }
    }

    /**
     * Atomically commits a batch of pre-staged `.tmp` files and/or directories into their final destinations.
     * Registers each item BEFORE moving `stagedTmp -> target` (immediately after moving any existing target to `.bak`),
     * so if ANY move fails mid-batch—even when restoring the current item itself also fails—every rollback failure and
     * every preserved backup path is verified and reported cleanly.
     */
    @Throws(BusinessException::class)
    internal fun commitBatchReplacementsAtomically(
        stagedItems: List<StagedReplacement>,
        fsOps: BatchFsOps = BatchFsOps.DEFAULT
    ) {
        val committed = ArrayList<CommittedReplacement>(stagedItems.size)
        try {
            for (item in stagedItems) {
                val normTarget = item.target.toAbsolutePath().normalize()
                val parent = normTarget.parent ?: throw BusinessException("无效的目标提交路径: $normTarget")
                Files.createDirectories(parent)

                var backupOld: Path? = null
                if (Files.exists(normTarget, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    if (!item.isDirectory && Files.isDirectory(normTarget, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        throw BusinessException("目标文件路径被目录占用，无法替换: $normTarget")
                    }
                    if (item.isDirectory && Files.isRegularFile(normTarget, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        throw BusinessException("目标目录路径被普通文件占用，无法替换: $normTarget")
                    }
                    val bak = parent.resolve(".${normTarget.fileName}.bak-${System.nanoTime()}-${UUID.randomUUID().toString().take(6)}")
                    fsOps.move(normTarget, bak)
                    backupOld = bak
                }
                // Register recovery state IMMEDIATELY once original target has been moved aside (or before creating new target)
                committed.add(CommittedReplacement(target = normTarget, backup = backupOld, isDirectory = item.isDirectory))
                try {
                    fsOps.move(item.stagedTmp, normTarget)
                } catch (moveErr: Exception) {
                    throw BusinessException("提交目标失败 ($normTarget): ${moveErr.message}", moveErr)
                }
            }
        } catch (err: Throwable) {
            val rollbackFailures = ArrayList<String>()
            for (entry in committed.asReversed()) {
                try {
                    if (Files.exists(entry.target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        val deleted = fsOps.deleteTree(entry.target)
                        if (!deleted || Files.exists(entry.target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                            val bakHint = entry.backup?.let { "（原备份保留于 $it）" } ?: ""
                            rollbackFailures.add("未能清理失败目标 ${entry.target}$bakHint")
                            continue
                        }
                    }
                    if (entry.backup != null) {
                        if (!Files.exists(entry.backup, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                            rollbackFailures.add("${entry.target} 的备份已缺失 (${entry.backup})")
                        } else {
                            fsOps.move(entry.backup, entry.target)
                            if (!Files.exists(entry.target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                                rollbackFailures.add("${entry.target} 还原后未就位（请检查 ${entry.backup}）")
                            }
                        }
                    }
                } catch (rbErr: Exception) {
                    val bakHint = entry.backup?.let { " (备份保留于 $it)" } ?: ""
                    rollbackFailures.add("${entry.target}$bakHint: ${rbErr.message}")
                }
            }
            if (rollbackFailures.isNotEmpty()) {
                val baseMsg = err.message ?: err.javaClass.simpleName
                throw BusinessException(
                    "$baseMsg；批量回滚部分失败（已保留备份）：${rollbackFailures.joinToString("; ")}",
                    err
                )
            }
            if (err is BusinessException) throw err
            throw BusinessException("批量发布失败并已回滚全部变更: ${err.message}", err)
        } finally {
            for (item in stagedItems) {
                if (Files.exists(item.stagedTmp, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    runCatching { fsOps.deleteTree(item.stagedTmp) }
                }
            }
        }
        // Entire batch succeeded -> delete backups cleanly
        for (entry in committed) {
            entry.backup?.let { bak ->
                if (Files.exists(bak, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    runCatching { fsOps.deleteTree(bak) }
                }
            }
        }
    }

    /**
     * Atomically replaces all selected module directories, scripts, and YMS cache in [sourceDiscDirectory] from
     * [stagingDiscDir] inside a single transactional batch (any failure rolls back all earlier replacements).
     */
    @JvmStatic
    fun syncSelectedStagedArtifactsToSourceDisc(
        stagingDiscDir: Path,
        sourceDiscDirectory: Path,
        selectedModuleCodes: Collection<String>,
        syncScriptsAndYmsCache: Boolean = true
    ) {
        val stagedItems = prepareSelectedArtifactReplacements(
            stagingDiscDir = stagingDiscDir,
            sourceDiscDirectory = sourceDiscDirectory,
            selectedModuleCodes = selectedModuleCodes,
            syncScriptsAndYmsCache = syncScriptsAndYmsCache
        )
        if (stagedItems.isNotEmpty()) {
            commitBatchReplacementsAtomically(stagedItems)
        }
    }

    private fun prepareSelectedArtifactReplacements(
        stagingDiscDir: Path,
        sourceDiscDirectory: Path,
        selectedModuleCodes: Collection<String>,
        syncScriptsAndYmsCache: Boolean,
        indicator: ProgressIndicator? = null
    ): List<StagedReplacement> {
        val normStaging = stagingDiscDir.toAbsolutePath().normalize()
        val normSource = sourceDiscDirectory.toAbsolutePath().normalize()
        if (normStaging == normSource) return emptyList()

        val stagedItems = ArrayList<StagedReplacement>()
        try {
            val sourcePkgDir = normSource.resolve("package")
            Files.createDirectories(sourcePkgDir)
            for (rawCode in selectedModuleCodes) {
                indicator?.checkCanceled()
                val code = rawCode.trim()
                if (!BipSqlModuleScanner.isValidSinglePathSegment(code)) continue
                val stagedMod = resolveSafePackageModuleDir(normStaging, code)
                if (stagedMod.isDirectory()) {
                    val targetMod = resolveSafePackageModuleDir(normSource, code)
                    val tmpMod = targetMod.parent.resolve(".${targetMod.fileName}.sync-${UUID.randomUUID().toString().take(8)}.tmp")
                    Files.createDirectories(tmpMod)
                    stagedItems.add(StagedReplacement(stagedTmp = tmpMod, target = targetMod, isDirectory = true))
                    copyDirectoryTree(stagedMod, tmpMod)
                }
            }
            if (syncScriptsAndYmsCache) {
                val stagedScripts = normStaging.resolve("scripts")
                if (stagedScripts.isDirectory()) {
                    indicator?.checkCanceled()
                    val targetScripts = normSource.resolve("scripts")
                    val tmpScripts = normSource.resolve(".scripts.sync-${UUID.randomUUID().toString().take(8)}.tmp")
                    Files.createDirectories(tmpScripts)
                    stagedItems.add(StagedReplacement(stagedTmp = tmpScripts, target = targetScripts, isDirectory = true))
                    if (targetScripts.isDirectory()) {
                        copyDirectoryTree(targetScripts, tmpScripts)
                    }
                    syncDatabaseScripts(stagedScripts, tmpScripts)
                }
                val stagedYmsCache = normStaging.resolve(LOCAL_YMS_APPS_DIR_REL)
                if (stagedYmsCache.isDirectory()) {
                    indicator?.checkCanceled()
                    val targetYmsCache = normSource.resolve(LOCAL_YMS_APPS_DIR_REL)
                    Files.createDirectories(targetYmsCache.parent)
                    val tmpYms = targetYmsCache.parent.resolve(".${targetYmsCache.fileName}.sync-${UUID.randomUUID().toString().take(8)}.tmp")
                    Files.createDirectories(tmpYms)
                    stagedItems.add(StagedReplacement(stagedTmp = tmpYms, target = targetYmsCache, isDirectory = true))
                    copyDirectoryTree(stagedYmsCache, tmpYms)
                }
            }
            return stagedItems
        } catch (t: Throwable) {
            for (item in stagedItems) {
                YonDevToolsPaths.deleteRecursivelyQuietly(item.stagedTmp)
            }
            throw t
        }
    }

    /**
     * Two-phase cancellable post-processing and atomic source-disc commit:
     * 1. **Cancellable prepare phase**: Validates and normalizes produced archives strictly inside [stagingDiscDir],
     *    then stages `.tmp` copies for ALL archives, selected module dirs, scripts, and YMS cache, checking
     *    [indicator]`?.checkCanceled()` throughout and right before the commit barrier.
     * 2. **Transactional batch commit phase**: Replaces every destination inside a single rollback-capable transaction
     *    so any failure mid-publish restores ALL earlier archives, modules, scripts, and cache to their pre-publish state.
     */
    @JvmStatic
    @JvmOverloads
    fun normalizeAndPublishStagedBuild(
        producedArchivesInStaging: List<Path>,
        stagingDiscDir: Path,
        sourceDiscDirectory: Path,
        selectedModuleCodes: Collection<String>,
        indicator: ProgressIndicator? = null,
        syncScriptsAndYmsCache: Boolean = true
    ): List<Path> {
        indicator?.checkCanceled()
        if (producedArchivesInStaging.isEmpty()) {
            throw BusinessException("未找到可发布的制盘归档产物，已中止发布")
        }
        indicator?.text = "正在标准化归档权限与平台目录结构（可随时取消）…"
        val normalizedInStaging = YprDiscArchiveNormalizer.normalizeProducedArchives(
            producedArchives = producedArchivesInStaging,
            discDirectory = stagingDiscDir,
            indicator = indicator,
            expectedModuleCodes = selectedModuleCodes
        )
        if (normalizedInStaging.isEmpty()) {
            throw BusinessException("标准化后未产出有效制盘归档，已中止发布")
        }

        // Prepare ALL archive swaps AND ALL selected module/script/cache swaps BEFORE mutating sourceDiscDirectory
        indicator?.checkCanceled()
        val archiveSwaps = prepareArchiveReplacements(
            producedArchivesInStaging = normalizedInStaging,
            stagingDiscDir = stagingDiscDir,
            sourceDiscDirectory = sourceDiscDirectory,
            indicator = indicator
        )
        val artifactSwaps = try {
            prepareSelectedArtifactReplacements(
                stagingDiscDir = stagingDiscDir,
                sourceDiscDirectory = sourceDiscDirectory,
                selectedModuleCodes = selectedModuleCodes,
                syncScriptsAndYmsCache = syncScriptsAndYmsCache,
                indicator = indicator
            )
        } catch (t: Throwable) {
            for (item in archiveSwaps) {
                runCatching { Files.deleteIfExists(item.stagedTmp) }
            }
            throw t
        }

        val allSwaps = archiveSwaps + artifactSwaps
        if (allSwaps.isEmpty()) {
            return normalizedInStaging
        }

        // Final cancellation barrier right before modifying any destination file in sourceDiscDirectory!
        try {
            indicator?.checkCanceled()
        } catch (t: Throwable) {
            for (item in allSwaps) {
                if (item.isDirectory) YonDevToolsPaths.deleteRecursivelyQuietly(item.stagedTmp)
                else runCatching { Files.deleteIfExists(item.stagedTmp) }
            }
            throw t
        }
        indicator?.isIndeterminate = true
        indicator?.text = "正在原子提交归档产物与模块目录（请勿关闭工程）…"
        commitBatchReplacementsAtomically(allSwaps)
        return archiveSwaps.map { it.target }
    }

    /**
     * Copies newly produced (and normalized) `.tar.gz` archives from `<stagingDiscDir>/output/...`
     * back into `<sourceDiscDirectory>/output/...` inside a single rollback-capable batch transaction,
     * returning their final paths in [sourceDiscDirectory].
     */
    @JvmStatic
    @JvmOverloads
    fun publishProducedArchivesToSourceDisc(
        producedArchivesInStaging: List<Path>,
        stagingDiscDir: Path,
        sourceDiscDirectory: Path,
        indicator: ProgressIndicator? = null
    ): List<Path> {
        indicator?.checkCanceled()
        val stagingOut = stagingDiscDir.toAbsolutePath().normalize().resolve("output").normalize()
        val targetOut = sourceDiscDirectory.toAbsolutePath().normalize().resolve("output").normalize()
        if (stagingOut == targetOut) return producedArchivesInStaging

        val archiveSwaps = prepareArchiveReplacements(
            producedArchivesInStaging = producedArchivesInStaging,
            stagingDiscDir = stagingDiscDir,
            sourceDiscDirectory = sourceDiscDirectory,
            indicator = indicator
        )
        try {
            indicator?.checkCanceled()
        } catch (t: Throwable) {
            for (item in archiveSwaps) {
                runCatching { Files.deleteIfExists(item.stagedTmp) }
            }
            throw t
        }
        indicator?.isIndeterminate = true
        indicator?.text = "正在原子提交归档产物与模块目录（请勿关闭工程）…"
        commitBatchReplacementsAtomically(archiveSwaps)
        return archiveSwaps.map { it.target }
    }

    private fun prepareArchiveReplacements(
        producedArchivesInStaging: List<Path>,
        stagingDiscDir: Path,
        sourceDiscDirectory: Path,
        indicator: ProgressIndicator? = null
    ): List<StagedReplacement> {
        val stagingOut = stagingDiscDir.toAbsolutePath().normalize().resolve("output").normalize()
        val targetOut = sourceDiscDirectory.toAbsolutePath().normalize().resolve("output").normalize()
        if (stagingOut == targetOut) return emptyList()

        val preparedSwaps = ArrayList<StagedReplacement>(producedArchivesInStaging.size)
        try {
            for (stagedArchive in producedArchivesInStaging) {
                indicator?.checkCanceled()
                val normArchive = stagedArchive.toAbsolutePath().normalize()
                val rel = if (normArchive.startsWith(stagingOut)) {
                    stagingOut.relativize(normArchive)
                } else {
                    normArchive.fileName
                }
                val dest = targetOut.resolve(rel).normalize()
                if (!dest.startsWith(targetOut)) {
                    throw BusinessException("归档输出路径越界: $dest")
                }
                Files.createDirectories(dest.parent)
                val tmpDest = dest.parent.resolve(".${dest.fileName}.${UUID.randomUUID().toString().take(8)}.tmp")
                preparedSwaps.add(StagedReplacement(stagedTmp = tmpDest, target = dest, isDirectory = false))
                Files.newInputStream(normArchive).use { input ->
                    Files.newOutputStream(tmpDest).use { output ->
                        val buf = ByteArray(65536)
                        while (true) {
                            indicator?.checkCanceled()
                            val r = input.read(buf)
                            if (r < 0) break
                            output.write(buf, 0, r)
                        }
                    }
                }
            }
            return preparedSwaps
        } catch (t: Throwable) {
            for (item in preparedSwaps) {
                runCatching { Files.deleteIfExists(item.stagedTmp) }
            }
            throw t
        }
    }

    private fun linkOrCopyDirectoryTree(
        sourceDir: Path,
        targetDir: Path,
        fileFilter: ((Path) -> Boolean)? = null
    ) {
        val normSource = sourceDir.toAbsolutePath().normalize()
        val normTarget = targetDir.toAbsolutePath().normalize()
        Files.createDirectories(normTarget)
        Files.walkFileTree(normSource, emptySet(), Int.MAX_VALUE, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (Files.isSymbolicLink(dir)) {
                    if (fileFilter == null) {
                        preserveSafeRelativeSymlink(normSource, normTarget, dir)
                    }
                    return FileVisitResult.SKIP_SUBTREE
                }
                if (fileFilter == null) {
                    val rel = normSource.relativize(dir)
                    Files.createDirectories(normTarget.resolve(rel))
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (file.fileName?.toString() == ".DS_Store") return FileVisitResult.CONTINUE
                if (fileFilter != null && !fileFilter(file)) return FileVisitResult.CONTINUE
                if (Files.isSymbolicLink(file)) {
                    preserveSafeRelativeSymlink(normSource, normTarget, file)
                    return FileVisitResult.CONTINUE
                }
                val rel = normSource.relativize(file)
                val dest = normTarget.resolve(rel)
                Files.createDirectories(dest.parent)
                Files.deleteIfExists(dest)
                try {
                    Files.createLink(dest, file)
                } catch (_: Exception) {
                    Files.copy(file, dest, StandardCopyOption.REPLACE_EXISTING)
                }
                return FileVisitResult.CONTINUE
            }
        })
    }

    /**
     * Atomically writes UTF-8 text to [targetFile] via a sibling temp file + `Files.move(..., REPLACE_EXISTING)`
     * so hard-linked files inherited from `sourceDiscDirectory` are unlinked rather than truncated in-place!
     */
    private fun writeStringAtomicallyUnlinking(targetFile: Path, content: String) {
        val normTarget = targetFile.toAbsolutePath().normalize()
        val parent = normTarget.parent ?: throw BusinessException("无效的文件写入路径: $targetFile")
        Files.createDirectories(parent)
        val tmp = parent.resolve(".${normTarget.fileName}.${UUID.randomUUID().toString().take(8)}.tmp")
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8)
            Files.move(tmp, normTarget, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun copyFileAtomicallyUnlinking(sourceFile: Path, targetFile: Path) {
        val normTarget = targetFile.toAbsolutePath().normalize()
        val parent = normTarget.parent ?: throw BusinessException("无效的文件复制路径: $targetFile")
        Files.createDirectories(parent)
        val tmp = parent.resolve(".${normTarget.fileName}.${UUID.randomUUID().toString().take(8)}.tmp")
        try {
            Files.copy(sourceFile, tmp, StandardCopyOption.REPLACE_EXISTING)
            Files.move(tmp, normTarget, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }
    private fun copyDirectoryTree(sourceDir: Path, targetDir: Path) {
        val normSource = sourceDir.toAbsolutePath().normalize()
        val normTarget = targetDir.toAbsolutePath().normalize()
        Files.walkFileTree(normSource, emptySet(), Int.MAX_VALUE, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (Files.isSymbolicLink(dir)) {
                    preserveSafeRelativeSymlink(normSource, normTarget, dir)
                    return FileVisitResult.SKIP_SUBTREE
                }
                val rel = normSource.relativize(dir)
                Files.createDirectories(normTarget.resolve(rel))
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (file.fileName?.toString() == ".DS_Store") return FileVisitResult.CONTINUE
                if (Files.isSymbolicLink(file)) {
                    preserveSafeRelativeSymlink(normSource, normTarget, file)
                    return FileVisitResult.CONTINUE
                }
                val rel = normSource.relativize(file)
                val dest = normTarget.resolve(rel)
                copyFileAtomicallyUnlinking(file, dest)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun preserveSafeRelativeSymlink(sourceRoot: Path, targetRoot: Path, symlinkPath: Path) {
        val linkTarget = Files.readSymbolicLink(symlinkPath)
        if (linkTarget.isAbsolute) {
            throw BusinessException("目录包含绝对路径符号链接，已中止同步以保护源盘: $symlinkPath -> $linkTarget")
        }
        val resolvedTarget = symlinkPath.parent.resolve(linkTarget).normalize()
        if (!resolvedTarget.startsWith(sourceRoot)) {
            throw BusinessException("目录包含越界符号链接，已中止同步以保护源盘: $symlinkPath -> $linkTarget")
        }
        val rel = sourceRoot.relativize(symlinkPath)
        val dest = targetRoot.resolve(rel).normalize()
        if (!dest.startsWith(targetRoot)) {
            throw BusinessException("非法的符号链接目标路径: $rel")
        }
        dest.parent?.let { Files.createDirectories(it) }
        Files.deleteIfExists(dest)
        Files.createSymbolicLink(dest, linkTarget)
    }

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
        legacyV1Jar: Boolean = false,
        onStage: (Int) -> Unit = {}
    ) {
        Files.createDirectories(discDirectory.resolve("package"))
        Files.createDirectories(discDirectory.resolve("scripts"))

        if (backendModules.isNotEmpty()) {
            onStage(3)
            stageBackendModules(project, backendModules, discDirectory, indicator)
        }
        if (frontendProjects.isNotEmpty()) {
            onStage(4)
            stageFrontendProjects(project, frontendProjects, discDirectory, indicator)
        }
        onStage(5)
        if (sqlModules.isNotEmpty()) {
            indicator?.text = "正在归集引擎脚本模块 (${sqlModules.size} 项)…"
            stageSqlScriptModules(sqlModules, discDirectory, legacyV1Jar)
        }

        // 1. Sync explicit or default workspace raw script directory (preserving YPR top-level subdirs like 0270_iuap_metadata/)
        val allowedSqlCodes = sqlModules.map { it.moduleCode.trim() }.filter { it.isNotEmpty() }.toSet()
        stageWorkspaceAndExternalScripts(
            workspaceRoot,
            discDirectory,
            scriptSourceDirectory,
            allowedSqlCodes,
            legacyV1Jar
        )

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
    @JvmOverloads
    fun stageBackendModulePackageDbScripts(
        ms: YmsWorkspaceScanner.YmsMicroserviceProject,
        discDirectory: Path,
        legacyV1Jar: Boolean = false
    ) {
        val safeModDir = resolveSafePackageModuleDir(discDirectory, ms.moduleName)
        val moduleScriptsDir = listOf(
            ms.moduleDir.resolve("scripts"),
            ms.rootParentPomDir.resolve("scripts")
        ).firstOrNull {
            it.resolve("db/DBDescribe.xml").isRegularFile() || it.resolve("DBDescribe.xml").isRegularFile()
        } ?: return

        val pkgDbRoot = safeModDir.resolve("db")
        YonDevToolsPaths.deleteRecursivelyQuietly(pkgDbRoot)

        if (legacyV1Jar) {
            // v1 copies `package/<mod>/db/*` directly into `Application/<mod>/.../resources/db/*`
            val srcDbDir = if (moduleScriptsDir.resolve("db/DBDescribe.xml").isRegularFile()) {
                moduleScriptsDir.resolve("db")
            } else {
                moduleScriptsDir
            }
            syncDatabaseScripts(srcDbDir, pkgDbRoot)
        } else {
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
     * for the current build, ensuring isolated staging directories only carry explicitly selected modules.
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

            val shouldPrune = strictSelectedOnly || name in knownSet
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
     * Computes the exact set of module codes eligible for pruning during a `PRODUCT_DISC` build:
     * - All modules discovered in the workspace (so unchecked workspace modules are pruned);
     * - External dependencies explicitly disabled (`installFlag == false`) in `product.yaml`.
     * Enabled external dependencies (`installFlag == true`) that do not exist in the workspace are preserved.
     */
    @JvmStatic
    fun computePrunableProductDiscModules(
        workspaceModuleCodes: Collection<String>,
        declaredDependencies: Collection<YprProductYamlModel.YprDependencyItem>
    ): Set<String> {
        val out = LinkedHashSet<String>()
        workspaceModuleCodes.map { it.trim() }.filter { it.isNotEmpty() }.forEach(out::add)
        declaredDependencies
            .filter { !it.installFlag }
            .map { it.code.trim() }
            .filter { it.isNotEmpty() }
            .forEach(out::add)
        return out
    }

    /**
     * Stages each `<pkgCode>-scripts` (`<service_type>sql</service_type>`) module according to the active YPR engine:
     * - **v2 (`legacyV1Jar == false`)**: `package/<code>/module.xml` + `package/<code>/db/<code>/db/...`
     * - **v1 (`legacyV1Jar == true`)**: `package/<code>/<code>.zip` (containing `module.xml`, eliminating
     *   `ZipException: zip END header not found` in `YPRUtils.queryModuleXmlPath`) + `package/<code>/db/...`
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
            val rawCode = sqlMod.moduleCode.trim()
            if (rawCode.isEmpty()) continue
            val code = requireSafeModuleCode(rawCode)
            val pkgModDir = resolveSafePackageModuleDir(discDirectory, code)
            YonDevToolsPaths.deleteRecursivelyQuietly(pkgModDir)
            Files.createDirectories(pkgModDir)

            val srcScriptsSubDir = sqlMod.moduleDir.resolve("scripts")
            val srcDbSubDir = sqlMod.moduleDir.resolve("db")
            if (legacyV1Jar) {
                val targetDbDir = pkgModDir.resolve("db")
                Files.createDirectories(targetDbDir)
                val nestedScriptsDb = srcScriptsSubDir.resolve("db")
                totalCopied += when {
                    nestedScriptsDb.isDirectory() && hasAnyValidSqlPayloadFile(nestedScriptsDb) ->
                        syncDatabaseScripts(nestedScriptsDb, targetDbDir)
                    srcDbSubDir.isDirectory() && hasAnyValidSqlPayloadFile(srcDbSubDir) ->
                        syncDatabaseScripts(srcDbSubDir, targetDbDir)
                    srcScriptsSubDir.isDirectory() && hasAnyValidSqlPayloadFile(srcScriptsSubDir) ->
                        syncDatabaseScripts(srcScriptsSubDir, targetDbDir)
                    nestedScriptsDb.isDirectory() ->
                        syncDatabaseScripts(nestedScriptsDb, targetDbDir)
                    srcDbSubDir.isDirectory() ->
                        syncDatabaseScripts(srcDbSubDir, targetDbDir)
                    srcScriptsSubDir.isDirectory() ->
                        syncDatabaseScripts(srcScriptsSubDir, targetDbDir)
                    else -> 0
                }
            } else {
                val targetDbDir = pkgModDir.resolve("db").resolve(code)
                Files.createDirectories(targetDbDir)
                totalCopied += when {
                    srcScriptsSubDir.isDirectory() && hasAnyValidSqlPayloadFile(srcScriptsSubDir) ->
                        syncDatabaseScripts(srcScriptsSubDir, targetDbDir)
                    srcDbSubDir.isDirectory() && hasAnyValidSqlPayloadFile(srcDbSubDir) ->
                        syncDatabaseScripts(srcDbSubDir, targetDbDir.resolve("db"))
                    srcScriptsSubDir.isDirectory() ->
                        syncDatabaseScripts(srcScriptsSubDir, targetDbDir)
                    srcDbSubDir.isDirectory() ->
                        syncDatabaseScripts(srcDbSubDir, targetDbDir.resolve("db"))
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
        allowedSqlModuleCodes: Set<String>? = null,
        legacyV1Jar: Boolean = false
    ) {
        if (scriptSourceDirectory != null) {
            syncExternalScriptSourceToDisc(
                scriptSourceDirectory,
                discDirectory,
                workspaceRoot,
                allowedSqlModuleCodes,
                legacyV1Jar
            )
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
        allowedSqlModuleCodes: Set<String>? = null,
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
        BipSqlModuleScanner.findInvalidSqlModuleNameAt(normalizedSrc)?.let { badCode ->
            throw BusinessException("SQL 模块 module.xml 中的模块编码非法，已拒绝归集: '$badCode'")
        }
        // If pointed at an official `<pkgCode>-scripts` SQL module, stage it into `package/<moduleCode>/`
        // ONLY when no module selection filter is active or the SQL module itself is explicitly selected!
        BipSqlModuleScanner.detectSqlModuleAt(normalizedSrc)?.let { sqlMod ->
            if (allowedSqlModuleCodes != null && sqlMod.moduleCode !in allowedSqlModuleCodes) {
                return 0
            }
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
        // Purge any stale legacy setup/yms.json from older plugin runs without wiping runtime secrets in ephemeral staging dirs
        val staleRootYms = discDirectory.resolve(YprProductYamlModel.LOCAL_YMS_JSON_REL)
        if (staleRootYms.isRegularFile()) {
            runCatching { Files.deleteIfExists(staleRootYms) }
            runCatching {
                val cfg = YprProductYamlModel.loadDiscConfig(discDirectory)
                val preserveRuntimeSecret = cfg.ymsConfig.ymsConsoleAccessSecret.isNotBlank()
                YprProductYamlModel.saveDiscConfig(discDirectory, cfg, includeSecrets = preserveRuntimeSecret)
            }
        }

        val cleanCodes = applicationCodes.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanCodes.isEmpty()) return null

        val discCfg = runCatching { YprProductYamlModel.loadDiscConfig(discDirectory) }.getOrNull()
        val settings = BipProjectSettings.getInstance(project)

        val origin = discCfg?.ymsConfig?.ymsConsoleUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: settings.effectiveYmsCloudOrigin().ifBlank { settings.effectiveWorkbenchOrigin() }
        if (origin.isBlank()) return null

        val envCode = discCfg?.ymsConfig?.ymsConsoleEnv?.trim()?.takeIf { it.isNotEmpty() }
            ?: settings.state.envCode.ifBlank { "dev" }
        val tenantId = discCfg?.ymsConfig?.ymsConsoleTenantId?.trim().orEmpty()
        val ak = discCfg?.ymsConfig?.ymsConsoleAccessKey?.trim()?.takeIf { it.isNotEmpty() }
            ?: settings.state.accessKey.trim()
        val sk = discCfg?.ymsConfig?.ymsConsoleAccessSecret?.trim()?.takeIf { it.isNotEmpty() }
            ?: BipCredentialStore.getAccessSecretForKey(project, ak).trim()

        val appsDir = discDirectory.resolve(LOCAL_YMS_APPS_DIR_REL)
        val expectedScope = computeYmsCacheScope(origin, envCode, tenantId)
        invalidateMismatchedYmsAppsCache(appsDir, expectedScope)

        val candidates = BipEndpointResolver.buildYprGenerateYmsJsonCandidateUrls(origin)
        if (candidates.isEmpty()) return null

        Files.createDirectories(appsDir)
        writeYmsCacheScopeMeta(appsDir, origin, envCode, tenantId)

        indicator?.text = "正在拉取平台微服务出盘配置 (generate/ymsjson)…"
        var anyAvailable = false
        val reusedCachedApps = mutableListOf<String>()
        for (appCode in cleanCodes) {
            if (!BipSqlModuleScanner.isValidSinglePathSegment(appCode)) continue
            val targetJsonFile = appsDir.resolve("$appCode.json")
            val reqJson = buildGenerateYmsJsonRequestBody(listOf(appCode), envCode, onlyModule = true)
            val treeArrayJson = fetchSingleAppYmsTreeJson(project, candidates, origin, reqJson, ak, sk)
            if (!treeArrayJson.isNullOrBlank()) {
                writeStringAtomicallyUnlinking(targetJsonFile, treeArrayJson)
                anyAvailable = true
            } else if (targetJsonFile.isRegularFile()) {
                reusedCachedApps.add(appCode)
                anyAvailable = true
            }
        }
        if (reusedCachedApps.isNotEmpty()) {
            indicator?.text = "平台离线或拉取失败，已复用同环境缓存配置 ($origin / $envCode): ${reusedCachedApps.joinToString(", ")}"
        }
        return if (anyAvailable) appsDir else null
    }

    @JvmStatic
    fun computeYmsCacheScope(origin: String?, envCode: String?, tenantId: String? = ""): String {
        val normOrigin = BipEndpointResolver.normalizeOrigin(origin.orEmpty()).lowercase()
        val normEnv = envCode?.trim().orEmpty().ifEmpty { "dev" }
        val normTenant = tenantId?.trim().orEmpty()
        return "$normOrigin|$normEnv|$normTenant"
    }

    @JvmStatic
    fun writeYmsCacheScopeMeta(appsDir: Path, origin: String, envCode: String, tenantId: String = "") {
        Files.createDirectories(appsDir)
        val meta = JsonObject().apply {
            addProperty("scope", computeYmsCacheScope(origin, envCode, tenantId))
            addProperty("origin", BipEndpointResolver.normalizeOrigin(origin))
            addProperty("env", envCode.trim().ifEmpty { "dev" })
            addProperty("tenantId", tenantId.trim())
        }
        writeStringAtomicallyUnlinking(appsDir.resolve(YMS_CACHE_META_FILE_NAME), COMPACT_GSON.toJson(meta))
    }

    @JvmStatic
    fun isYmsAppsCacheScopeCompatible(
        appsDir: Path,
        origin: String?,
        envCode: String?,
        tenantId: String? = ""
    ): Boolean {
        val metaFile = appsDir.resolve(YMS_CACHE_META_FILE_NAME)
        if (!metaFile.isRegularFile()) {
            // Unscoped legacy/manual fixtures without _cache-meta.json remain readable unless an active origin changed it
            return true
        }
        val recordedScope = runCatching {
            val obj = JsonParser.parseString(Files.readString(metaFile, StandardCharsets.UTF_8)).asJsonObject
            obj.get("scope")?.asString.orEmpty()
        }.getOrDefault("")
        if (recordedScope.isEmpty()) return false
        val expectedOrigin = BipEndpointResolver.normalizeOrigin(origin.orEmpty())
        if (expectedOrigin.isEmpty()) return true
        return recordedScope == computeYmsCacheScope(expectedOrigin, envCode, tenantId)
    }

    @JvmStatic
    fun invalidateMismatchedYmsAppsCache(appsDir: Path, expectedScope: String): Boolean {
        if (!appsDir.isDirectory()) return false
        val metaFile = appsDir.resolve(YMS_CACHE_META_FILE_NAME)
        val recordedScope = if (metaFile.isRegularFile()) {
            runCatching {
                JsonParser.parseString(Files.readString(metaFile, StandardCharsets.UTF_8))
                    .asJsonObject.get("scope")?.asString.orEmpty()
            }.getOrDefault("")
        } else {
            ""
        }
        if (recordedScope == expectedScope && recordedScope.isNotEmpty()) {
            return false
        }
        // Either unscoped legacy cache from a previous version or scope changed -> purge cached *.json files
        runCatching {
            Files.list(appsDir).use { stream ->
                stream.filter { it.isRegularFile() && it.fileName.toString().endsWith(".json") }
                    .toList()
                    .forEach { Files.deleteIfExists(it) }
            }
        }
        return true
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
            stageBackendWarFile(discDirectory, resolvedWar, ms.moduleName)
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
    @JvmOverloads
    fun stageBackendWarFile(
        discDirectory: Path,
        warFile: Path,
        explicitModuleCode: String? = null
    ): Path {
        val fileName = warFile.fileName.toString()
        val rawCode = explicitModuleCode?.trim()?.takeIf { it.isNotEmpty() }
            ?: fileName.removeSuffix("-module.war").removeSuffix(".war")
        val moduleCode = requireSafeModuleCode(rawCode)
        val targetDir = resolveSafePackageModuleDir(discDirectory, moduleCode)
        Files.createDirectories(targetDir)
        Files.list(targetDir).use { stream ->
            stream.filter { it.isRegularFile() && it.fileName.toString().endsWith(".war") && it.fileName != warFile.fileName }
                .toList()
                .forEach { Files.deleteIfExists(it) }
        }
        val targetWar = targetDir.resolve(fileName)
        copyFileAtomicallyUnlinking(warFile, targetWar)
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
        requireSafeModuleCode(cleanCode)
        val outputBuildDir = locateFrontendDistDir(feDirectory)
            ?: throw BusinessException("未在前端工程 $feDirectory 下找到构建输出目录 (dist / build / yonyoucloud-buildproduct)")

        val targetAppDir = resolveSafePackageModuleDir(discDirectory, cleanCode)
        Files.createDirectories(targetAppDir)
        val zipPath = targetAppDir.resolve("$cleanCode.zip")
        val tmpZipPath = targetAppDir.resolve(".$cleanCode.${UUID.randomUUID().toString().take(8)}.zip.tmp")

        val isYonyouBuildProduct = outputBuildDir.fileName?.toString() == "yonyoucloud-buildproduct"
        val effectiveDomain = domainKey.trim().ifEmpty {
            if (cleanCode.startsWith("ynf-")) cleanCode else cleanCode.removeSuffix("-fe").ifEmpty { cleanCode }
        }
        val pkgJson = feDirectory.resolve("package.json")
        val isMdfProject = isYonyouBuildProduct || inferFrontendNginxMode(feDirectory, cleanCode) == "mdf"
        val moduleXmlBytes = resolveFrontendModuleXmlBytes(feDirectory, outputBuildDir, cleanCode, effectiveDomain)

        try {
            ZipOutputStream(Files.newOutputStream(tmpZipPath), StandardCharsets.UTF_8).use { zos ->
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
                        if (isValidFrontendPayloadFile(file)) {
                            val rel = outputBuildDir.relativize(file).toString().replace('\\', '/')
                            if (rel.isNotEmpty()) sortedFiles.add(rel to file)
                        }
                        return FileVisitResult.CONTINUE
                    }
                })
                if (sortedFiles.isEmpty()) {
                    throw BusinessException("前端构建目录 [$outputBuildDir] 不包含任何有效业务产物文件，已拒绝生成空前端包")
                }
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
                        if (isValidFrontendPayloadFile(file)) {
                            val rel = outputBuildDir.relativize(file).toString().replace('\\', '/')
                            if (rel.isNotEmpty()) sortedFiles.add(rel to file)
                        }
                        return FileVisitResult.CONTINUE
                    }
                })
                if (sortedFiles.isEmpty()) {
                    throw BusinessException("前端构建目录 [$outputBuildDir] 不包含任何有效业务产物文件，已拒绝生成空前端包")
                }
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
            Files.move(tmpZipPath, zipPath, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmpZipPath)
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
        val normSource = sourceDbDir.toAbsolutePath().normalize()
        val normTarget = targetScriptsDir.toAbsolutePath().normalize()
        if (!normSource.exists() || !normSource.isDirectory()) {
            return 0
        }
        var copied = 0
        Files.walkFileTree(normSource, emptySet(), Int.MAX_VALUE, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (Files.isSymbolicLink(dir)) {
                    preserveSafeRelativeSymlink(normSource, normTarget, dir)
                    copied++
                    return FileVisitResult.SKIP_SUBTREE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (file.fileName?.toString() == ".DS_Store") {
                    return FileVisitResult.CONTINUE
                }
                if (Files.isSymbolicLink(file)) {
                    preserveSafeRelativeSymlink(normSource, normTarget, file)
                    copied++
                    return FileVisitResult.CONTINUE
                }
                val rel = normSource.relativize(file)
                val dest = normTarget.resolve(rel)
                copyFileAtomicallyUnlinking(file, dest)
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

    private val IGNORED_PAYLOAD_SYSTEM_OR_PLACEHOLDER_FILES = setOf(
        ".ds_store",
        "thumbs.db",
        "desktop.ini",
        ".gitkeep",
        ".keep",
        ".placeholder",
        ".gitignore"
    )

    internal fun isIgnoredPayloadFileName(fileName: String): Boolean {
        if (fileName.isEmpty() || fileName.startsWith("._")) {
            return true
        }
        return fileName.lowercase() in IGNORED_PAYLOAD_SYSTEM_OR_PLACEHOLDER_FILES
    }

    internal fun hasAnyValidSqlPayloadFile(dir: Path): Boolean {
        if (!dir.isDirectory()) return false
        return runCatching {
            Files.walk(dir).use { stream ->
                stream.anyMatch { path ->
                    if (!Files.isRegularFile(path) && !Files.isSymbolicLink(path)) {
                        return@anyMatch false
                    }
                    val name = path.fileName?.toString().orEmpty()
                    !isIgnoredPayloadFileName(name)
                }
            }
        }.getOrDefault(false)
    }

    internal fun isValidFrontendPayloadFile(file: Path): Boolean {
        if (!file.isRegularFile()) return false
        val name = file.fileName?.toString().orEmpty()
        return !isIgnoredPayloadFileName(name)
    }

    private fun locateFrontendDistDir(feDir: Path): Path? {
        // Note: yonyoucloud-buildproduct (created by MDF build.js / ynpm-tool) must be zipped as root
        // so its internal `<domainKey>/module.xml` and `<domainKey>/version/private_version.json` layout is preserved.
        val candidates = listOf(
            feDir.resolve("yonyoucloud-buildproduct"),
            feDir.resolve("dist"),
            feDir.resolve("build")
        )
        return candidates.firstOrNull { it.isDirectory() && hasAnyValidFrontendPayloadFile(it) }
    }

    private fun hasAnyValidFrontendPayloadFile(dir: Path): Boolean {
        return runCatching {
            Files.walk(dir).use { stream -> stream.anyMatch { isValidFrontendPayloadFile(it) } }
        }.getOrDefault(false)
    }

    private fun buildNodeBuildJsCommandLine(
        project: Project,
        feDir: Path,
        registryUrl: String? = null
    ): GeneralCommandLine {
        val state = BipProjectSettings.getInstance(project).state
        val configuredNodeDir = state.nodeBinDirectoryPath
        val nodeExe = BipFrontendDepsService.resolveNodeExecutable(configuredNodeDir)
        return BipFrontendDepsService.createIsolatedNodeCommandLine(
            executable = nodeExe,
            workingDir = feDir,
            args = listOf("build.js"),
            configuredNodeDir = configuredNodeDir,
            registryUrl = registryUrl,
            skipSslVerify = state.npmSkipSslVerify,
            extraCaCertsPath = state.nodeExtraCaCertsPath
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
