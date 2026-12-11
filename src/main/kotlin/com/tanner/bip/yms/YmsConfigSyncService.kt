package com.tanner.bip.yms

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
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
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

object YmsConfigSyncService {

    const val IP_NODE_MAPPING_FILE: String = "ip_node_mapping.json"
    const val REMOTE_IP_NODE_MAPPING_SNAPSHOT_FILE: String = ".ip_node_mapping.remote.json"
    const val IP_NODE_MAPPING_SCOPE_FILE: String = ".ip_node_mapping.scope"
    const val CONSOLE_CONFIG_SCOPE_FILE: String = ".yms_console_config.scope"
    private val REQUIRED_CORE_CONFIGS = listOf(
        "module_config.json",
        "yms_middleware.json",
        "yonbip_config.json"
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
        settings.hydrateFromVsCodeIfMissing(project)
        val state = settings.state
        val ymsCloudOrigin = settings.effectiveYmsCloudOrigin(project)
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

        // Phase 1B: Pull YMS Console configuration JSONs in memory (or verify existing cached console configs belong to the SAME environment scope!)
        var freshConsoleFiles: Map<String, String>? = null
        if (localModules.isNotEmpty()) {
            val candidateUrls = BipEndpointResolver.buildYmsConfigPullCandidateUrls(
                ymsCloudOrigin,
                envCode,
                localModules.map { it.name }
            )
            try {
                val rawConfig = fetchConsoleConfigWithFallbacks(project, candidateUrls, ymsCloudOrigin)
                val filesMap = parseConsoleConfigResponse(rawConfig)
                val serialized = LinkedHashMap<String, String>(filesMap.size)
                for ((fileName, jsonElement) in filesMap) {
                    resolveSafeConfigFile(configDir, fileName)
                    serialized[fileName] = PRETTY_GSON.toJson(jsonElement)
                }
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

        // Phase 2: Commit the validated bundle atomically — write data files FIRST, and update scope markers LAST!
        if (freshRemoteMapping != null) {
            writeRemoteIpNodeMappingSnapshot(configDir, ymsCloudOrigin, envCode, freshRemoteMapping)
        }
        writeScopedIpNodeMapping(configDir, ymsCloudOrigin, envCode, patchedMapping)
        written.add(IP_NODE_MAPPING_FILE)

        if (freshConsoleFiles != null) {
            for ((fileName, jsonText) in freshConsoleFiles) {
                val safeTarget = resolveSafeConfigFile(configDir, fileName)
                writeTextAtomically(safeTarget, jsonText)
                written.add(safeTarget.fileName.toString())
            }
            writeTextAtomically(configDir.resolve(CONSOLE_CONFIG_SCOPE_FILE), currentScope)
        }

        // 3. Merge project-local overrides (.vscode/yms-local-config -> legacy .idea/yms-local-config -> .yon-devtools/yms/local-config)
        YonDevToolsPaths.projectRoot(project)?.let { root ->
            mergeLocalOverrideDirectory(YonDevToolsPaths.vsCodeYmsLocalConfigDir(root), configDir)
            mergeLocalOverrideDirectory(YonDevToolsPaths.legacyIdeaYmsLocalConfigDir(root), configDir)
            mergeLocalOverrideDirectory(YonDevToolsPaths.projectYmsLocalConfigDir(root), configDir)
        }

        // 4. Ensure <ymsHome>/cacerts includes workbench & ymsCloud certificates
        val cacertsOutcome = YmsTrustStoreUtil.ensureYmsHomeCacertsWithStatus(
            project = project,
            ymsHome = ymsHome,
            httpsOrigins = listOf(settings.effectiveWorkbenchOrigin(project), ymsCloudOrigin),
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
     * Atomically writes YMS Console core config JSONs and commits [CONSOLE_CONFIG_SCOPE_FILE] last.
     */
    @JvmStatic
    fun writeScopedConsoleConfigs(
        configDir: Path,
        origin: String,
        envCode: String,
        filesMap: Map<String, JsonElement>
    ) {
        Files.createDirectories(configDir)
        for ((fileName, jsonElement) in filesMap) {
            val safeTarget = resolveSafeConfigFile(configDir, fileName)
            writeTextAtomically(safeTarget, PRETTY_GSON.toJson(jsonElement))
        }
        writeTextAtomically(
            configDir.resolve(CONSOLE_CONFIG_SCOPE_FILE),
            computeIpNodeMappingScope(origin, envCode)
        )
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
            val routeScope = readScopeMarker(configDir.resolve(IP_NODE_MAPPING_SCOPE_FILE))
            if (routeScope != expectedScope) {
                throw BusinessException(
                    "YMS 路由配置 (ip_node_mapping.json) 的环境作用域与当前项目环境 ($expectedOrigin | ${expectedEnvCode ?: "dev"}) 不一致，请先重新同步 YMS 配置"
                )
            }
        }
        val hasCoreFiles = hasAnyCoreConfigFiles(configDir)
        if (requireConsoleConfigs && !hasRequiredCachedConfigs(configDir)) {
            throw BusinessException("YMS 核心配置文件不完整（缺少 module_config.json / yms_middleware.json / yonbip_config.json），请先同步 YMS 配置")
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
            if (key.endsWith(".json")) {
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
        val legacyIdeaTarget = YonDevToolsPaths.legacyIdeaYmsLocalConfigDir(root).resolve("yms_middleware.json")
        if (!target.isRegularFile() && legacyIdeaTarget.isRegularFile()) {
            Files.copy(legacyIdeaTarget, target)
            runCatching {
                Files.deleteIfExists(legacyIdeaTarget)
                val legacyDir = legacyIdeaTarget.parent
                if (legacyDir != null && legacyDir.isDirectory()) {
                    val empty = Files.list(legacyDir).use { !it.findAny().isPresent }
                    if (empty) Files.deleteIfExists(legacyDir)
                }
            }
        }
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

    private fun hasRequiredCachedConfigs(configDir: Path): Boolean =
        REQUIRED_CORE_CONFIGS.all { configDir.resolve(it).isRegularFile() }
}
