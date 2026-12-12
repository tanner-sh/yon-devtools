package com.tanner.bip.yms

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.tanner.base.BusinessException
import com.tanner.base.YonDevToolsPaths
import com.tanner.bip.client.BipEndpointResolver
import com.tanner.bip.client.BipHttpClient
import com.tanner.bip.client.BipNetworkUtil
import com.tanner.bip.config.BipProjectSettings
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

object YmsConfigSyncService {

    const val IP_NODE_MAPPING_FILE: String = "ip_node_mapping.json"
    const val REMOTE_IP_NODE_MAPPING_SNAPSHOT_FILE: String = ".ip_node_mapping.remote.json"
    const val IP_NODE_MAPPING_SCOPE_FILE: String = ".ip_node_mapping.scope"
    const val CONSOLE_CONFIG_SCOPE_FILE: String = ".yms_console_config.scope"
    const val CONSOLE_CONFIG_MANIFEST_FILE: String = ".yms_console_config.manifest"
    private val REQUIRED_CORE_CONFIGS = listOf(
        "module_config.json",
        "yms_middleware.json",
        "yonbip_config.json"
    )
    private val KNOWN_CONSOLE_MANAGED_JSONS = setOf(
        "module_config.json",
        "yms_middleware.json",
        "yonbip_config.json",
        "application_config.json",
        "datasource_config.json",
        "log_config.json",
        "rpc_config.json"
    )
    private val SAFE_JSON_FILE_NAME_REGEX = Regex("^[a-zA-Z0-9._-]+\\.json$")
    private val PRETTY_GSON = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

    data class SyncSummary(
        val configDir: Path,
        val writtenFiles: List<String>,
        val usedCachedFallback: Boolean,
        val warnings: List<String>,
        val cacertsUpdated: Boolean = false
    )

    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun syncAllToYmsHome(
        project: Project,
        ymsHome: Path,
        localModules: List<YmsHomeDeployService.DeployedYmsModule>,
        forceRefreshCacerts: Boolean = false
    ): SyncSummary {
        val settings = BipProjectSettings.getInstance(project)
        val state = settings.state
        val ymsCloudOrigin = settings.effectiveYmsCloudOrigin()
        if (ymsCloudOrigin.isBlank()) {
            throw BusinessException("请先在「Tools -> Yon DevTools -> YonBIP 旗舰版」中配置工作台或 YMSCloud 地址")
        }

        val configDir = ymsHome.resolve("config")
        Files.createDirectories(configDir)
        val warnings = mutableListOf<String>()
        val written = mutableListOf<String>()
        var fallbackUsed = false

        val envCode = state.envCode.ifBlank { "dev" }
        val currentScope = computeIpNodeMappingScope(ymsCloudOrigin, envCode)
        val bindIp = BipNetworkUtil.resolveLocalBindIpv4(state.serverBindAddress, state.serverBindAddressPattern)
        val port = state.serverPort

        // Phase 1A: Pull & compute ip_node_mapping.json strictly in memory (do NOT touch disk until the whole config bundle is validated!)
        var freshRemoteMapping: JsonObject? = null
        val baseMappingObj: JsonObject = try {
            val mappingUrl = BipEndpointResolver.buildIpNodeMappingUrl(ymsCloudOrigin, envCode)
            val rawMapping = BipHttpClient.getWithAkSk(project, mappingUrl)
            val cleanRemote = extractIpNodeMappingData(rawMapping)
            freshRemoteMapping = cleanRemote
            cleanRemote
        } catch (e: Exception) {
            val cachedBaseline = resolveOfflineBaseIpNodeMapping(
                configDir = configDir,
                localBindIp = bindIp,
                localPort = port,
                expectedOrigin = ymsCloudOrigin,
                expectedEnvCode = envCode
            )
            if (cachedBaseline != null) {
                fallbackUsed = true
                warnings.add("拉取远端 ip_node_mapping.json 失败 (${e.message})，已基于同环境缓存基准更新当前勾选的本机路由")
                cachedBaseline
            } else {
                throw BusinessException("拉取 ip_node_mapping.json 失败: ${e.message}")
            }
        }

        val localRdbgaItems = localModules.map {
            RdbgaCodec.RdbgaItem(it.name, it.context, bindIp, port)
        }
        val externalItems = RdbgaCodec.parsePlain(state.externalRdbgaEntries)
        val patchedMapping = applyLocalModuleMappings(baseMappingObj, localRdbgaItems + externalItems)

        // Phase 1B: Pull YMS Console configuration JSONs in memory and verify FULL core config completeness
        // (or verify existing cached console configs belong to the SAME environment scope!).
        var freshConsoleFiles: Map<String, String>? = null
        if (localModules.isNotEmpty()) {
            val candidateUrls = BipEndpointResolver.buildYmsConfigPullCandidateUrls(
                ymsCloudOrigin,
                envCode,
                localModules.map { it.name }
            )
            try {
                val rawConfig = fetchConsoleConfigWithFallbacks(project, candidateUrls, ymsCloudOrigin)
                val filesMap = validateCompleteConsoleConfigBundle(parseConsoleConfigResponse(rawConfig))
                val serialized = serializeValidatedConsoleConfigs(configDir, filesMap)
                freshConsoleFiles = serialized
            } catch (e: Exception) {
                if (hasScopedRequiredCachedConfigs(configDir, ymsCloudOrigin, envCode)) {
                    fallbackUsed = true
                    warnings.add("拉取 YMS 配置中心文件失败 (${e.message})，已回退使用同环境本地缓存配置启动")
                } else {
                    throw BusinessException("拉取 YMS 配置中心文件失败，且本地缺少当前环境 ($ymsCloudOrigin | $envCode) 的有效缓存配置: ${e.message}")
                }
            }
        } else if (hasAnyCoreConfigFiles(configDir) && !isConsoleConfigScopeCompatible(configDir, ymsCloudOrigin, envCode)) {
            throw BusinessException("当前 YMS Home 残留了其他环境的中间件配置文件，请先部署模块拉取当前环境 ($ymsCloudOrigin | $envCode) 配置或清理 YMS Home")
        }

        // Phase 2: Build the complete next config directory inside a sibling staging directory and swap atomically,
        // so any failure preserves the previous complete config bundle & scope markers untouched!
        val normConfigDir = configDir.toAbsolutePath().normalize()
        val configParent = normConfigDir.parent ?: throw BusinessException("无效的 YMS 配置目录路径: $configDir")
        Files.createDirectories(configParent)
        val stagingConfigDir = configParent.resolve(".${normConfigDir.fileName}.sync-${UUID.randomUUID().toString().take(8)}.tmp")
        try {
            Files.createDirectories(stagingConfigDir)
            val staleConsoleFilesToDrop = if (freshConsoleFiles != null) {
                resolvePreviouslyManagedConsoleFiles(normConfigDir) + setOf(CONSOLE_CONFIG_SCOPE_FILE, CONSOLE_CONFIG_MANIFEST_FILE)
            } else {
                emptySet()
            }
            copyExistingConfigEntriesExcluding(normConfigDir, stagingConfigDir, staleConsoleFilesToDrop)

            if (freshRemoteMapping != null) {
                writeRemoteIpNodeMappingSnapshot(stagingConfigDir, ymsCloudOrigin, envCode, freshRemoteMapping)
            }
            writeScopedIpNodeMapping(stagingConfigDir, ymsCloudOrigin, envCode, patchedMapping)
            written.add(IP_NODE_MAPPING_FILE)

            if (freshConsoleFiles != null) {
                for ((fileName, jsonText) in freshConsoleFiles) {
                    val safeTarget = resolveSafeConfigFile(stagingConfigDir, fileName)
                    writeTextAtomically(safeTarget, jsonText)
                    written.add(safeTarget.fileName.toString())
                }
                writeTextAtomically(
                    stagingConfigDir.resolve(CONSOLE_CONFIG_MANIFEST_FILE),
                    freshConsoleFiles.keys.sorted().joinToString("\n")
                )
                writeTextAtomically(stagingConfigDir.resolve(CONSOLE_CONFIG_SCOPE_FILE), currentScope)
            }

            // 3. Merge project-local overrides (.yon-devtools/yms/local-config)
            YonDevToolsPaths.projectRoot(project)?.let { root ->
                mergeLocalOverrideDirectory(YonDevToolsPaths.projectYmsLocalConfigDir(root), stagingConfigDir)
            }

            verifyConfigBundleScope(
                configDir = stagingConfigDir,
                expectedOrigin = ymsCloudOrigin,
                expectedEnvCode = envCode,
                requireConsoleConfigs = localModules.isNotEmpty()
            )
            swapConfigDirectoryAtomically(stagingConfigDir, normConfigDir)
        } finally {
            if (Files.exists(stagingConfigDir)) {
                YonDevToolsPaths.deleteRecursivelyQuietly(stagingConfigDir)
            }
        }

        // 4. Ensure <ymsHome>/cacerts includes workbench & ymsCloud certificates
        val cacertsOutcome = YmsTrustStoreUtil.ensureYmsHomeCacertsWithStatus(
            project = project,
            ymsHome = ymsHome,
            httpsOrigins = listOf(settings.effectiveWorkbenchOrigin(), ymsCloudOrigin),
            forceRefresh = forceRefreshCacerts
        )
        if (forceRefreshCacerts && !cacertsOutcome.second) {
            warnings.add("未能从远端 HTTPS 端点拉取新证书，已保留现有 cacerts 信任库")
        }

        return SyncSummary(
            configDir = configDir,
            writtenFiles = written.distinct(),
            usedCachedFallback = fallbackUsed,
            warnings = warnings,
            cacertsUpdated = cacertsOutcome.second
        )
    }

    private const val SNAPSHOT_SCOPE_KEY = "__yon_devtools_scope__"
    private const val SNAPSHOT_DATA_KEY = "data"

    @JvmStatic
    fun computeIpNodeMappingScope(origin: String?, envCode: String?): String {
        val normOrigin = BipEndpointResolver.normalizeOrigin(origin.orEmpty()).lowercase()
        val normEnv = envCode?.trim().orEmpty().ifEmpty { "dev" }
        return "$normOrigin|$normEnv"
    }

    /**
     * Persists ONLY the remote clean baseline snapshot (`.ip_node_mapping.remote.json`), whose scope is embedded
     * inside its own JSON envelope. Never prematurely updates [IP_NODE_MAPPING_SCOPE_FILE], which tracks the on-disk
     * `ip_node_mapping.json` and is updated strictly AFTER `ip_node_mapping.json` is atomically written.
     */
    @JvmStatic
    fun writeRemoteIpNodeMappingSnapshot(
        configDir: Path,
        origin: String,
        envCode: String,
        cleanRemoteData: JsonObject
    ) {
        Files.createDirectories(configDir)
        val scope = computeIpNodeMappingScope(origin, envCode)
        val envelope = JsonObject().apply {
            addProperty(SNAPSHOT_SCOPE_KEY, scope)
            add(SNAPSHOT_DATA_KEY, cleanRemoteData.deepCopy())
        }
        writeTextAtomically(
            configDir.resolve(REMOTE_IP_NODE_MAPPING_SNAPSHOT_FILE),
            PRETTY_GSON.toJson(envelope)
        )
    }

    /**
     * Atomically writes `ip_node_mapping.json` first and commits its companion [IP_NODE_MAPPING_SCOPE_FILE] only
     * after the mapping file itself is safely moved into place.
     */
    @JvmStatic
    fun writeScopedIpNodeMapping(
        configDir: Path,
        origin: String,
        envCode: String,
        mappingData: JsonObject
    ) {
        Files.createDirectories(configDir)
        val scope = computeIpNodeMappingScope(origin, envCode)
        writeTextAtomically(
            configDir.resolve(IP_NODE_MAPPING_FILE),
            PRETTY_GSON.toJson(mappingData)
        )
        writeTextAtomically(
            configDir.resolve(IP_NODE_MAPPING_SCOPE_FILE),
            scope
        )
    }

    /**
     * Validates that [filesMap] contains a complete YMS Console core config set ([REQUIRED_CORE_CONFIGS]),
     * stages the updated directory atomically (purging stale console-managed JSONs from any previous environment),
     * and commits [CONSOLE_CONFIG_SCOPE_FILE] strictly after all files are written—leaving existing files and scope
     * untouched if validation or staging fails.
     */
    @JvmStatic
    @Throws(BusinessException::class)
    fun writeScopedConsoleConfigs(
        configDir: Path,
        origin: String,
        envCode: String,
        filesMap: Map<String, JsonElement>
    ) {
        val normConfigDir = configDir.toAbsolutePath().normalize()
        val validated = validateCompleteConsoleConfigBundle(filesMap)
        val serialized = serializeValidatedConsoleConfigs(normConfigDir, validated)
        val parent = normConfigDir.parent ?: throw BusinessException("无效的 YMS 配置目录路径: $configDir")
        Files.createDirectories(parent)
        val stagingDir = parent.resolve(".${normConfigDir.fileName}.console-${UUID.randomUUID().toString().take(8)}.tmp")
        try {
            Files.createDirectories(stagingDir)
            val staleToDrop = resolvePreviouslyManagedConsoleFiles(normConfigDir) +
                setOf(CONSOLE_CONFIG_SCOPE_FILE, CONSOLE_CONFIG_MANIFEST_FILE)
            copyExistingConfigEntriesExcluding(normConfigDir, stagingDir, staleToDrop)
            for ((fileName, jsonText) in serialized) {
                val safeTarget = resolveSafeConfigFile(stagingDir, fileName)
                writeTextAtomically(safeTarget, jsonText)
            }
            writeTextAtomically(
                stagingDir.resolve(CONSOLE_CONFIG_MANIFEST_FILE),
                serialized.keys.sorted().joinToString("\n")
            )
            writeTextAtomically(
                stagingDir.resolve(CONSOLE_CONFIG_SCOPE_FILE),
                computeIpNodeMappingScope(origin, envCode)
            )
            swapConfigDirectoryAtomically(stagingDir, normConfigDir)
        } finally {
            if (Files.exists(stagingDir)) {
                YonDevToolsPaths.deleteRecursivelyQuietly(stagingDir)
            }
        }
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun validateCompleteConsoleConfigBundle(filesMap: Map<String, JsonElement>): Map<String, JsonElement> {
        val cleaned = LinkedHashMap<String, JsonElement>(filesMap.size)
        for ((key, value) in filesMap) {
            validateSafeJsonConfigFileName(key)
            if (key == IP_NODE_MAPPING_FILE) continue
            if (value.isJsonNull) continue
            cleaned[key] = value
        }
        val missingOrInvalidCore = REQUIRED_CORE_CONFIGS.filter { coreFile ->
            val elem = cleaned[coreFile]
            elem == null || (!elem.isJsonObject && !elem.isJsonArray)
        }
        if (missingOrInvalidCore.isNotEmpty()) {
            throw BusinessException(
                "YMS 配置中心返回的配置不完整（缺少或格式非法: ${missingOrInvalidCore.joinToString(", ")}），已拒绝部分更新以免混用旧环境配置"
            )
        }
        return cleaned
    }

    private fun serializeValidatedConsoleConfigs(
        configDir: Path,
        validatedFiles: Map<String, JsonElement>
    ): LinkedHashMap<String, String> {
        val serialized = LinkedHashMap<String, String>(validatedFiles.size)
        for ((fileName, jsonElement) in validatedFiles) {
            resolveSafeConfigFile(configDir, fileName)
            serialized[fileName] = PRETTY_GSON.toJson(jsonElement)
        }
        return serialized
    }

    private fun resolvePreviouslyManagedConsoleFiles(configDir: Path): Set<String> {
        val out = LinkedHashSet<String>(KNOWN_CONSOLE_MANAGED_JSONS)
        val manifest = configDir.resolve(CONSOLE_CONFIG_MANIFEST_FILE)
        if (manifest.isRegularFile()) {
            runCatching {
                Files.readAllLines(manifest, StandardCharsets.UTF_8)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && SAFE_JSON_FILE_NAME_REGEX.matches(it) && it != IP_NODE_MAPPING_FILE }
                    .forEach(out::add)
            }
        }
        return out
    }

    private fun copyExistingConfigEntriesExcluding(
        sourceDir: Path,
        targetDir: Path,
        excludedNames: Set<String>
    ) {
        val normSource = sourceDir.toAbsolutePath().normalize()
        if (!Files.isDirectory(normSource, LinkOption.NOFOLLOW_LINKS)) return
        val normTarget = targetDir.toAbsolutePath().normalize()
        Files.walkFileTree(normSource, emptySet(), Int.MAX_VALUE, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir == normSource) {
                    return FileVisitResult.CONTINUE
                }
                if (Files.isSymbolicLink(dir)) {
                    throw BusinessException("YMS 配置目录包含符号链接，无法安全切换配置目录: $dir")
                }
                val rel = normSource.relativize(dir)
                val destDir = normTarget.resolve(rel).normalize()
                if (!destDir.startsWith(normTarget)) {
                    throw BusinessException("非法的 YMS 配置子目录路径: $rel")
                }
                Files.createDirectories(destDir)
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (Files.isSymbolicLink(file)) {
                    throw BusinessException("YMS 配置目录包含符号链接，无法安全切换配置目录: $file")
                }
                val rel = normSource.relativize(file)
                if (rel.nameCount == 1 && rel.fileName?.toString().orEmpty() in excludedNames) {
                    return FileVisitResult.CONTINUE
                }
                if (attrs.isRegularFile) {
                    val destFile = normTarget.resolve(rel).normalize()
                    if (!destFile.startsWith(normTarget)) {
                        throw BusinessException("非法的 YMS 配置文件路径: $rel")
                    }
                    destFile.parent?.let { Files.createDirectories(it) }
                    Files.copy(file, destFile, LinkOption.NOFOLLOW_LINKS, StandardCopyOption.REPLACE_EXISTING)
                }
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun swapConfigDirectoryAtomically(stagingDir: Path, targetDir: Path) {
        val normTarget = targetDir.toAbsolutePath().normalize()
        val parent = normTarget.parent ?: throw BusinessException("无效的配置目录替换路径: $targetDir")
        Files.createDirectories(parent)
        var backupOld: Path? = null
        if (Files.exists(normTarget, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(normTarget)) {
                throw BusinessException("YMS 配置目录为符号链接，拒绝覆盖切换: $normTarget")
            }
            val bak = parent.resolve(".${normTarget.fileName}.bak-${System.nanoTime()}")
            Files.move(normTarget, bak, StandardCopyOption.REPLACE_EXISTING)
            backupOld = bak
        }
        try {
            Files.move(stagingDir, normTarget, StandardCopyOption.REPLACE_EXISTING)
        } catch (moveErr: Exception) {
            var rollbackErr: Throwable? = null
            if (backupOld != null && Files.exists(backupOld, LinkOption.NOFOLLOW_LINKS) && !Files.exists(normTarget, LinkOption.NOFOLLOW_LINKS)) {
                rollbackErr = runCatching { Files.move(backupOld, normTarget, StandardCopyOption.REPLACE_EXISTING) }.exceptionOrNull()
            }
            val detail = if (rollbackErr != null) {
                "原子切换 YMS 配置目录失败: ${moveErr.message}；回滚亦失败 (${rollbackErr.message})，原配置已保留在备份目录: $backupOld"
            } else {
                "原子切换 YMS 配置目录失败: ${moveErr.message}"
            }
            throw BusinessException(detail, moveErr)
        }
        backupOld?.let { YonDevToolsPaths.deleteRecursivelyQuietly(it) }
    }

    @JvmStatic
    fun hasScopedRequiredCachedConfigs(
        configDir: Path,
        expectedOrigin: String?,
        expectedEnvCode: String?
    ): Boolean {
        if (!hasRequiredCachedConfigs(configDir)) {
            return false
        }
        if (expectedOrigin.isNullOrBlank()) {
            return true
        }
        return isConsoleConfigScopeCompatible(configDir, expectedOrigin, expectedEnvCode)
    }

    @JvmStatic
    fun isConsoleConfigScopeCompatible(
        configDir: Path,
        expectedOrigin: String,
        expectedEnvCode: String?
    ): Boolean {
        val expectedScope = computeIpNodeMappingScope(expectedOrigin, expectedEnvCode)
        val marker = configDir.resolve(CONSOLE_CONFIG_SCOPE_FILE)
        if (!marker.isRegularFile()) {
            return false
        }
        val recorded = runCatching { Files.readString(marker, StandardCharsets.UTF_8).trim() }.getOrNull()
        return recorded == expectedScope
    }

    /**
     * Verifies before YMS launch that all present configuration artifacts under [configDir] (`ip_node_mapping.json`
     * and console middleware configs) match the current project's `(expectedOrigin, expectedEnvCode)` scope so mixed
     * cross-environment configs can never be handed to YMSLauncher.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun verifyConfigBundleScope(
        configDir: Path,
        expectedOrigin: String?,
        expectedEnvCode: String?,
        requireConsoleConfigs: Boolean = false
    ) {
        if (expectedOrigin.isNullOrBlank()) {
            return
        }
        val expectedScope = computeIpNodeMappingScope(expectedOrigin, expectedEnvCode)
        val mappingFile = configDir.resolve(IP_NODE_MAPPING_FILE)
        if (mappingFile.isRegularFile()) {
            validateIpNodeMappingFile(mappingFile)
            val routeScope = readScopeMarker(configDir.resolve(IP_NODE_MAPPING_SCOPE_FILE))
            if (routeScope != expectedScope) {
                throw BusinessException(
                    "YMS 路由配置 (ip_node_mapping.json) 的环境作用域与当前项目环境 ($expectedOrigin | ${expectedEnvCode ?: "dev"}) 不一致，请先重新同步 YMS 配置"
                )
            }
        }
        val hasCoreFiles = hasAnyCoreConfigFiles(configDir)
        if (requireConsoleConfigs || hasCoreFiles) {
            val invalidCore = findInvalidCoreCachedConfigs(configDir)
            if (invalidCore.isNotEmpty()) {
                throw BusinessException(
                    "YMS 核心配置文件不完整或已损坏（${invalidCore.joinToString(", ")}），请先重新同步 YMS 配置"
                )
            }
        }
        if (requireConsoleConfigs || hasCoreFiles) {
            val consoleScope = readScopeMarker(configDir.resolve(CONSOLE_CONFIG_SCOPE_FILE))
            if (consoleScope != expectedScope) {
                throw BusinessException(
                    "YMS 配置中心文件 (yonbip_config / yms_middleware) 的环境作用域与当前项目环境 ($expectedOrigin | ${expectedEnvCode ?: "dev"}) 不一致，已阻止混用旧环境配置启动"
                )
            }
        }
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun validateIpNodeMappingFile(mappingFile: Path) {
        if (!mappingFile.isRegularFile()) {
            throw BusinessException("YMS 路由配置文件不存在: $mappingFile")
        }
        val raw = try {
            Files.readString(mappingFile, StandardCharsets.UTF_8).trim()
        } catch (e: Exception) {
            throw BusinessException("读取 YMS 路由配置 (ip_node_mapping.json) 失败: ${e.message}", e)
        }
        if (raw.isEmpty()) {
            throw BusinessException("YMS 路由配置 (ip_node_mapping.json) 内容为空，请先重新同步 YMS 配置")
        }
        val parsed = try {
            val reader = JsonReader(java.io.StringReader(raw))
            reader.strictness = com.google.gson.Strictness.STRICT
            val element = readJsonElementStrict(reader)
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw IllegalArgumentException("JSON 末尾存在多余非法内容")
            }
            element
        } catch (e: Exception) {
            throw BusinessException("YMS 路由配置 (ip_node_mapping.json) JSON 格式损坏，请先重新同步 YMS 配置: ${e.message}", e)
        }
        if (!parsed.isJsonObject) {
            throw BusinessException("YMS 路由配置 (ip_node_mapping.json) 顶层必须是 JSON 对象，请先重新同步 YMS 配置")
        }
        val rootObj = parsed.asJsonObject
        for ((moduleKey, value) in rootObj.entrySet()) {
            if (!value.isJsonObject) {
                throw BusinessException("YMS 路由配置 (ip_node_mapping.json) 中模块 [$moduleKey] 必须是 JSON 对象，请先重新同步 YMS 配置")
            }
            val entryObj = value.asJsonObject
            if (entryObj.has("context")) {
                val ctx = entryObj.get("context")
                if (!ctx.isJsonPrimitive || !ctx.asJsonPrimitive.isString) {
                    throw BusinessException("YMS 路由配置 (ip_node_mapping.json) 中模块 [$moduleKey] 的 context 字段无效，请先重新同步 YMS 配置")
                }
            }
            if (entryObj.has("ip_nodes")) {
                val nodes = entryObj.get("ip_nodes")
                if (!nodes.isJsonArray) {
                    throw BusinessException("YMS 路由配置 (ip_node_mapping.json) 中模块 [$moduleKey] 的 ip_nodes 必须是数组，请先重新同步 YMS 配置")
                }
                for (nodeEl in nodes.asJsonArray) {
                    if (!nodeEl.isJsonPrimitive || !nodeEl.asJsonPrimitive.isString || nodeEl.asString.isBlank()) {
                        throw BusinessException("YMS 路由配置 (ip_node_mapping.json) 中模块 [$moduleKey] 的 ip_nodes 包含无效节点地址，请先重新同步 YMS 配置")
                    }
                }
            }
        }
    }

    private fun readJsonElementStrict(reader: JsonReader): JsonElement {
        return when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> {
                val obj = JsonObject()
                reader.beginObject()
                while (reader.hasNext()) {
                    val name = reader.nextName()
                    obj.add(name, readJsonElementStrict(reader))
                }
                reader.endObject()
                obj
            }
            JsonToken.BEGIN_ARRAY -> {
                val arr = com.google.gson.JsonArray()
                reader.beginArray()
                while (reader.hasNext()) {
                    arr.add(readJsonElementStrict(reader))
                }
                reader.endArray()
                arr
            }
            JsonToken.STRING -> com.google.gson.JsonPrimitive(reader.nextString())
            JsonToken.NUMBER -> {
                val rawNum = reader.nextString()
                com.google.gson.JsonPrimitive(java.math.BigDecimal(rawNum))
            }
            JsonToken.BOOLEAN -> com.google.gson.JsonPrimitive(reader.nextBoolean())
            JsonToken.NULL -> {
                reader.nextNull()
                com.google.gson.JsonNull.INSTANCE
            }
            else -> throw IllegalArgumentException("非法 JSON Token: ${reader.peek()}")
        }
    }

    private fun readScopeMarker(marker: Path): String? =
        if (marker.isRegularFile()) {
            runCatching { Files.readString(marker, StandardCharsets.UTF_8).trim() }.getOrNull()
        } else {
            null
        }

    private fun hasAnyCoreConfigFiles(configDir: Path): Boolean =
        REQUIRED_CORE_CONFIGS.any { configDir.resolve(it).isRegularFile() }

    private fun writeTextAtomically(target: Path, content: String) {
        val normTarget = target.toAbsolutePath().normalize()
        val parent = normTarget.parent ?: throw BusinessException("无效的配置文件路径: $target")
        Files.createDirectories(parent)
        val tmp = parent.resolve(".${normTarget.fileName}.${UUID.randomUUID().toString().take(8)}.tmp")
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8)
            Files.move(tmp, normTarget, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    @JvmStatic
    @JvmOverloads
    fun resolveOfflineBaseIpNodeMapping(
        configDir: Path,
        localBindIp: String? = null,
        localPort: Int? = null,
        expectedOrigin: String? = null,
        expectedEnvCode: String? = null
    ): JsonObject? {
        val hasExpectedScope = !expectedOrigin.isNullOrBlank()
        val expectedScope = if (hasExpectedScope) computeIpNodeMappingScope(expectedOrigin, expectedEnvCode) else null
        val remoteSnapshot = configDir.resolve(REMOTE_IP_NODE_MAPPING_SNAPSHOT_FILE)
        if (remoteSnapshot.isRegularFile()) {
            val parsedSnapshot = runCatching {
                JsonParser.parseString(Files.readString(remoteSnapshot, StandardCharsets.UTF_8)).asJsonObject
            }.getOrNull()
            if (parsedSnapshot != null) {
                if (parsedSnapshot.has(SNAPSHOT_SCOPE_KEY)) {
                    val recordedScope = runCatching { parsedSnapshot.get(SNAPSHOT_SCOPE_KEY)?.asString }.getOrNull().orEmpty()
                    val dataObj = runCatching { parsedSnapshot.getAsJsonObject(SNAPSHOT_DATA_KEY) }.getOrNull()
                    if (expectedScope != null && recordedScope != expectedScope) {
                        // Environment or platform origin changed -> refuse to reuse another environment's routing table!
                        return null
                    }
                    if (dataObj != null) {
                        return dataObj.deepCopy()
                    }
                } else if (!hasExpectedScope) {
                    // Legacy unscoped snapshot object (accepted only when caller did not enforce an environment scope)
                    return parsedSnapshot.deepCopy()
                } else {
                    return null
                }
            }
        }

        // When caller enforces an expected (origin, envCode) scope, only fall back to ip_node_mapping.json if its
        // companion scope marker exists and matches expectedScope — never accept unscoped or cross-environment files!
        if (expectedScope != null) {
            val scopeMarker = configDir.resolve(IP_NODE_MAPPING_SCOPE_FILE)
            val recordedFallbackScope = if (scopeMarker.isRegularFile()) {
                runCatching { Files.readString(scopeMarker, StandardCharsets.UTF_8).trim() }.getOrNull()
            } else {
                null
            }
            if (recordedFallbackScope != expectedScope) {
                return null
            }
        }

        val mappingFile = configDir.resolve(IP_NODE_MAPPING_FILE)
        if (!mappingFile.isRegularFile()) return null
        val loaded = runCatching {
            JsonParser.parseString(Files.readString(mappingFile, StandardCharsets.UTF_8)).asJsonObject
        }.getOrNull() ?: return null
        // Fallback when .ip_node_mapping.remote.json was absent (unscoped caller) or corrupted (verified same-scope): strip stale localBindIp:localPort entries
        val localEndpoint = if (!localBindIp.isNullOrBlank() && localPort != null) "${localBindIp.trim()}:$localPort" else null
        if (localEndpoint != null) {
            val toRemove = loaded.entrySet()
                .filter { (_, v) ->
                    val nodes = (v as? JsonObject)?.getAsJsonArray("ip_nodes")
                    nodes != null && nodes.size() == 1 && nodes[0].asString == localEndpoint
                }
                .map { it.key }
            toRemove.forEach(loaded::remove)
        }
        return loaded
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun extractIpNodeMappingData(responseBody: String): JsonObject {
        val root = try {
            JsonParser.parseString(responseBody).asJsonObject
        } catch (e: Exception) {
            throw BusinessException("解析 ip_node_mapping 响应失败: ${e.message}")
        }
        val code = root.get("code")?.takeIf { !it.isJsonNull }?.asInt
        if (code != null && code != 200) {
            val msg = root.get("message")?.takeIf { !it.isJsonNull }?.asString ?: responseBody.take(200)
            throw BusinessException("平台返回异常 ($code): $msg")
        }
        val data = root.get("data")
        if (data == null || !data.isJsonObject) {
            throw BusinessException("ip_node_mapping 响应缺少有效的 data 对象")
        }
        return data.asJsonObject.deepCopy()
    }

    @JvmStatic
    fun applyLocalModuleMappings(
        baseMappings: JsonObject,
        overrideItems: List<RdbgaCodec.RdbgaItem>
    ): JsonObject {
        val copy = baseMappings.deepCopy()
        for (item in overrideItems) {
            val moduleKey = item.module.trim()
            if (moduleKey.isEmpty()) continue
            val existing = copy.get(moduleKey)?.takeIf { it.isJsonObject }?.asJsonObject?.deepCopy()
                ?: JsonObject()
            existing.addProperty("context", item.normalizedContext())
            val nodesArr = com.google.gson.JsonArray().apply {
                add("${item.host.trim()}:${item.port}")
            }
            existing.add("ip_nodes", nodesArr)
            copy.add(moduleKey, existing)
        }
        return copy
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun parseConsoleConfigResponse(responseBody: String): Map<String, JsonElement> {
        val root = try {
            JsonParser.parseString(responseBody).asJsonObject
        } catch (e: Exception) {
            throw BusinessException("解析 YMS 配置中心 JSON 失败: ${e.message}")
        }
        val errMsg = root.get("error_message")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
        if (errMsg.isNotBlank()) {
            throw BusinessException(errMsg)
        }
        val out = LinkedHashMap<String, JsonElement>()
        for ((key, value) in root.entrySet()) {
            if (key.endsWith(".json") && !value.isJsonNull) {
                validateSafeJsonConfigFileName(key)
                out[key] = value
            }
        }
        return out
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun resolveSafeConfigFile(configDir: Path, fileName: String): Path {
        validateSafeJsonConfigFileName(fileName)
        val normalizedDir = configDir.toAbsolutePath().normalize()
        val resolved = normalizedDir.resolve(fileName).normalize()
        if (resolved.parent != normalizedDir) {
            throw BusinessException("非法的 YMS 配置文件路径: $fileName")
        }
        return resolved
    }

    private fun validateSafeJsonConfigFileName(fileName: String) {
        if (fileName.contains('/') ||
            fileName.contains('\\') ||
            fileName.contains("..") ||
            !SAFE_JSON_FILE_NAME_REGEX.matches(fileName)
        ) {
            throw BusinessException("非法的 YMS 配置文件名: $fileName")
        }
    }

    @JvmStatic
    fun mergeLocalOverrideDirectory(localOverrideDir: Path, targetConfigDir: Path) {
        if (!localOverrideDir.isDirectory()) return
        Files.createDirectories(targetConfigDir)
        Files.list(localOverrideDir).use { files ->
            files.filter { it.isRegularFile() && it.fileName.toString().endsWith(".json") }
                .forEach { overrideFile ->
                    val srcObj = runCatching {
                        JsonParser.parseString(Files.readString(overrideFile, StandardCharsets.UTF_8)).asJsonObject
                    }.getOrNull() ?: return@forEach

                    val targetFile = targetConfigDir.resolve(overrideFile.fileName)
                    val targetObj = if (targetFile.isRegularFile()) {
                        runCatching {
                            JsonParser.parseString(Files.readString(targetFile, StandardCharsets.UTF_8)).asJsonObject
                        }.getOrNull() ?: JsonObject()
                    } else {
                        JsonObject()
                    }

                    val merged = shallowMergeJsonObjects(targetObj, srcObj)
                    Files.writeString(targetFile, PRETTY_GSON.toJson(merged), StandardCharsets.UTF_8)
                }
        }
    }

    @JvmStatic
    fun shallowMergeJsonObjects(target: JsonObject, overrideObj: JsonObject): JsonObject {
        val result = target.deepCopy()
        for ((key, overrideVal) in overrideObj.entrySet()) {
            val existingVal = result.get(key)
            if (existingVal != null && existingVal.isJsonObject && overrideVal.isJsonObject) {
                val mergedChild = existingVal.asJsonObject.deepCopy()
                for ((ck, cv) in overrideVal.asJsonObject.entrySet()) {
                    mergedChild.add(ck, cv)
                }
                result.add(key, mergedChild)
            } else {
                result.add(key, overrideVal)
            }
        }
        return result
    }

    @JvmStatic
    fun createOrOpenLocalMiddlewareOverride(project: Project): Path {
        val root = YonDevToolsPaths.projectRoot(project) ?: throw IllegalStateException("未找到项目根目录")
        val targetDir = YonDevToolsPaths.ensureProjectYmsLocalConfigDir(root)
        val target = targetDir.resolve("yms_middleware.json")
        if (!target.isRegularFile()) {
            val detectedApp = runCatching {
                YmsWorkspaceScanner.scan(root).microservices.firstOrNull()?.moduleName
            }.getOrNull().orEmpty().ifBlank { "my-app-name" }
            val template = """
                {
                  "objectStorage.clients": {
                    "${detectedApp}_logicStorage": {
                      "name": "${detectedApp}_logicStorage",
                      "apps": "$detectedApp",
                      "pool": "local-file-storage",
                      "appBucketName": ""
                    }
                  }
                }
            """.trimIndent() + "\n"
            Files.writeString(target, template, StandardCharsets.UTF_8)
        }
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(target)?.let { vf ->
            FileEditorManager.getInstance(project).openFile(vf, true)
        }
        return target
    }

    private fun fetchConsoleConfigWithFallbacks(
        project: Project,
        candidateUrls: List<String>,
        originUrl: String
    ): String {
        var lastError: Exception? = null
        for (url in candidateUrls) {
            try {
                val body = BipHttpClient.getWithAkSk(project, url)
                val trimmed = body.trimStart()
                if (trimmed.startsWith("{")) {
                    return body
                }
                lastError = BusinessException("接口返回非 JSON 响应: ${trimmed.take(120)}")
            } catch (e: Exception) {
                lastError = e
            }
        }
        // Fallback to authenticated web session cookie if available
        val firstUrl = candidateUrls.firstOrNull()
        if (firstUrl != null) {
            runCatching {
                val resp = BipHttpClient.getBytesWithCookie(project, firstUrl, originUrl)
                val text = resp.bodyAsUtf8().trimStart()
                if (resp.statusCode in 200..299 && text.startsWith("{")) {
                    return text
                }
            }
        }
        throw lastError ?: BusinessException("未能获取到有效的 YMS 配置中心响应")
    }

    @JvmStatic
    fun findInvalidCoreCachedConfigs(configDir: Path): List<String> {
        val problems = ArrayList<String>()
        for (coreFile in REQUIRED_CORE_CONFIGS) {
            val path = configDir.resolve(coreFile)
            if (!path.isRegularFile()) {
                problems.add("$coreFile(缺失)")
                continue
            }
            val raw = runCatching { Files.readString(path, StandardCharsets.UTF_8) }.getOrNull()
            if (raw.isNullOrBlank()) {
                problems.add("$coreFile(空文件)")
                continue
            }
            val parsed = runCatching { JsonParser.parseString(raw) }.getOrNull()
            if (parsed == null || (!parsed.isJsonObject && !parsed.isJsonArray)) {
                problems.add("$coreFile(JSON格式非法)")
            }
        }
        return problems
    }

    private fun hasRequiredCachedConfigs(configDir: Path): Boolean =
        findInvalidCoreCachedConfigs(configDir).isEmpty()
}
