package com.tanner.bip.script

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.tanner.base.BusinessException
import com.tanner.bip.client.BipEndpointResolver
import com.tanner.bip.client.BipHttpClient
import com.tanner.bip.config.BipProjectSettings
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Exports platform metadata components (`0270_iuap_metadata`), UIMeta bill Mongo zips (`exportMongoZip`),
 * and rule-based web preset data (`script/queryResult`) using session cookies (auto-extracted from CDP Chrome).
 */
object PlatformWebScriptExporter {

    const val METADATA_SUBDIR_NAME: String = "0270_iuap_metadata"
    private val prettyGson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

    @JvmStatic
    fun buildUiMetaExportUrl(workbenchOrigin: String): String {
        val origin = requireOrigin(workbenchOrigin)
        return "$origin/iuap-metadata-ui/rest/uimeta/v1/publish/exportMongoZip"
    }

    @JvmStatic
    fun buildUiMetaRequestJson(
        ownDomain: String,
        ypdBillNos: List<String>,
        ynfBillNos: List<String>
    ): String {
        val domain = ownDomain.trim()
        if (domain.isEmpty()) {
            throw BusinessException("所属领域/微服务编码 (ownDomain) 不能为空")
        }
        val ypdClean = ypdBillNos.map { it.trim() }.filter { it.isNotEmpty() }
        val ynfClean = ynfBillNos.map { it.trim() }.filter { it.isNotEmpty() }
        if (ypdClean.isEmpty() && ynfClean.isEmpty()) {
            throw BusinessException("请至少填写一个 YPD 单据编码或 YNF 单据编码")
        }
        val payload = JsonObject().apply {
            addProperty("ownDomain", domain)
            add("ypdBillNoList", JsonArray().apply { ypdClean.forEach(::add) })
            add("ynfBillNoList", JsonArray().apply { ynfClean.forEach(::add) })
        }
        return prettyGson.toJson(payload)
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun exportUiMetaMongoZip(
        project: Project,
        ownDomain: String,
        ypdBillNos: List<String>,
        ynfBillNos: List<String>,
        outputDirectory: Path
    ): Path {
        val origin = requireProjectOrigin(project)
        val url = buildUiMetaExportUrl(origin)
        val bodyJson = buildUiMetaRequestJson(ownDomain, ypdBillNos, ynfBillNos)
        val resp = BipHttpClient.postJsonBytesWithCookie(project, url, bodyJson, origin)
        EngineScriptDownloader.validateZipResponseOrThrow(resp)

        Files.createDirectories(outputDirectory)
        val safeDomain = sanitizeFileName(ownDomain.trim())
        val zipPath = outputDirectory.resolve("uimeta-$safeDomain.zip")
        Files.write(zipPath, resp.body)
        refreshVfs(outputDirectory)
        return zipPath
    }

    @JvmStatic
    fun buildMetadataComponentUrl(
        workbenchOrigin: String,
        componentUri: String,
        secret: String = ""
    ): String {
        val origin = requireOrigin(workbenchOrigin)
        val uriTrimmed = componentUri.trim()
        if (uriTrimmed.isEmpty()) {
            throw BusinessException("元数据组件 URI 不能为空")
        }
        val encUri = URLEncoder.encode(uriTrimmed, StandardCharsets.UTF_8)
        val encSecret = URLEncoder.encode(secret.trim(), StandardCharsets.UTF_8)
        return "$origin/iuap-metadata-base/ext/deploy/downloadByComponent?uri=$encUri&secret=$encSecret&fromApp=metadataTools"
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun downloadMetadataComponents(
        project: Project,
        componentUris: List<String>,
        secret: String,
        outputRootDirectory: Path
    ): List<Path> {
        val cleanUris = componentUris.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanUris.isEmpty()) {
            throw BusinessException("请至少输入一个元数据组件 URI")
        }
        val origin = requireProjectOrigin(project)
        val metadataDir = outputRootDirectory.resolve(METADATA_SUBDIR_NAME)
        Files.createDirectories(metadataDir)

        val savedFiles = mutableListOf<Path>()
        val usedFileNamesLower = HashSet<String>()
        val ownerIndex = loadMetadataFileOwnerIndex(metadataDir)
        for (uri in cleanUris) {
            val url = buildMetadataComponentUrl(origin, uri, secret)
            val resp = BipHttpClient.getBytesWithCookie(project, url, origin)
            validateMetadataResponseOrThrow(uri, resp)
            val ext = sniffMetadataFileExtension(resp)
            val uniqueFileName = allocateUniqueMetadataFileName(
                componentUri = uri,
                extension = ext,
                usedFileNamesLower = usedFileNamesLower,
                metadataDir = metadataDir,
                ownerByFileLower = ownerIndex
            )
            val filePath = metadataDir.resolve(uniqueFileName)
            Files.write(filePath, resp.body)
            saveMetadataFileOwnerIndex(metadataDir, ownerIndex)
            savedFiles.add(filePath)
        }
        refreshVfs(metadataDir)
        return savedFiles
    }

    private const val METADATA_OWNER_INDEX_FILE = ".yon-metadata-index.json"

    @JvmStatic
    fun loadMetadataFileOwnerIndex(metadataDir: Path): MutableMap<String, String> {
        val indexFile = metadataDir.resolve(METADATA_OWNER_INDEX_FILE)
        val result = LinkedHashMap<String, String>()
        if (!Files.isRegularFile(indexFile)) return result
        val obj = runCatching {
            JsonParser.parseString(Files.readString(indexFile, StandardCharsets.UTF_8)).asJsonObject
        }.getOrNull() ?: return result
        for ((k, v) in obj.entrySet()) {
            if (v != null && v.isJsonPrimitive) {
                result[k.lowercase()] = v.asString
            }
        }
        return result
    }

    @JvmStatic
    fun saveMetadataFileOwnerIndex(metadataDir: Path, ownerByFileLower: Map<String, String>) {
        Files.createDirectories(metadataDir)
        val obj = JsonObject()
        for ((k, v) in ownerByFileLower) {
            obj.addProperty(k.lowercase(), v)
        }
        Files.writeString(
            metadataDir.resolve(METADATA_OWNER_INDEX_FILE),
            prettyGson.toJson(obj),
            StandardCharsets.UTF_8
        )
    }

    @JvmStatic
    @JvmOverloads
    fun allocateUniqueMetadataFileName(
        componentUri: String,
        extension: String,
        usedFileNamesLower: MutableSet<String>,
        metadataDir: Path? = null,
        ownerByFileLower: MutableMap<String, String>? = null
    ): String {
        val baseName = sanitizeFileName(componentUri)
        val cleanExt = extension.trim().trimStart('.').ifEmpty { "dat" }

        fun tryClaim(candidate: String): Boolean {
            val key = candidate.lowercase()
            if (key in usedFileNamesLower) return false
            if (metadataDir != null) {
                val recordedOwner = ownerByFileLower?.get(key)
                val existsOnDisk = Files.exists(metadataDir.resolve(candidate))
                if (recordedOwner != null && recordedOwner != componentUri) {
                    return false
                }
                if (recordedOwner == null && existsOnDisk) {
                    return false
                }
            }
            usedFileNamesLower.add(key)
            ownerByFileLower?.put(key, componentUri)
            return true
        }

        val primary = "$baseName.$cleanExt"
        if (tryClaim(primary)) {
            return primary
        }
        val digestHex = HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(componentUri.toByteArray(StandardCharsets.UTF_8))
        )
        for (len in listOf(8, 16, 32, 64)) {
            val candidate = "${baseName}_${digestHex.take(len)}.$cleanExt"
            if (tryClaim(candidate)) {
                return candidate
            }
        }
        val full = "${baseName}_$digestHex.$cleanExt"
        usedFileNamesLower.add(full.lowercase())
        ownerByFileLower?.put(full.lowercase(), componentUri)
        return full
    }

    @JvmStatic
    fun buildWebQueryResultUrl(workbenchOrigin: String): String {
        val origin = requireOrigin(workbenchOrigin)
        return "$origin/iuap-apcom-migration/script/queryResult"
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun exportWebQueryResult(
        project: Project,
        requestJson: String,
        outputFile: Path
    ): Path {
        val trimmedReq = requestJson.trim()
        if (trimmedReq.isEmpty()) {
            throw BusinessException("查询规则 JSON 请求体不能为空")
        }
        try {
            val parsed = JsonParser.parseString(trimmedReq)
            if (!parsed.isJsonObject) {
                throw BusinessException("查询规则请求体必须是 JSON 对象")
            }
        } catch (e: BusinessException) {
            throw e
        } catch (e: Exception) {
            throw BusinessException("查询规则 JSON 格式不合法: ${e.message}")
        }

        val origin = requireProjectOrigin(project)
        val url = buildWebQueryResultUrl(origin)
        val resp = BipHttpClient.postJsonBytesWithCookie(project, url, trimmedReq, origin)
        validateWebQueryResponseOrThrow(resp)

        val formattedText = runCatching {
            prettyGson.toJson(JsonParser.parseString(resp.bodyAsUtf8()))
        }.getOrElse { resp.bodyAsUtf8() }

        outputFile.parent?.let { Files.createDirectories(it) }
        Files.writeString(outputFile, formattedText, StandardCharsets.UTF_8)
        outputFile.parent?.let(::refreshVfs)
        return outputFile
    }

    @JvmStatic
    fun splitMultiValueInput(rawText: String?): List<String> {
        if (rawText.isNullOrBlank()) return emptyList()
        return rawText.split(',', ';', '\n', '\r')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun validateMetadataResponseOrThrow(uri: String, resp: BipHttpClient.BinaryResponse) {
        if (resp.statusCode !in 200..299) {
            val errMsg = EngineScriptDownloader.extractJsonErrorMessage(resp.bodyAsUtf8().trim())
                ?: resp.bodyAsUtf8().take(200)
            throw BusinessException("下载元数据组件 [$uri] 失败 (HTTP ${resp.statusCode}): $errMsg")
        }
        if (resp.body.isEmpty()) {
            throw BusinessException("下载元数据组件 [$uri] 返回内容为空")
        }
        val text = resp.bodyAsUtf8().trim()
        if (text.startsWith("{")) {
            val parsed = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            if (parsed != null) {
                val statusStr = (parsed.get("status") ?: parsed.get("code"))
                    ?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString
                if (statusStr in setOf("0", "500", "401", "403", "error", "fail")) {
                    val msg = EngineScriptDownloader.extractJsonErrorMessage(text) ?: text.take(200)
                    throw BusinessException("下载元数据组件 [$uri] 失败: $msg")
                }
            }
        }
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun validateWebQueryResponseOrThrow(resp: BipHttpClient.BinaryResponse) {
        val text = resp.bodyAsUtf8().trim()
        if (resp.statusCode !in 200..299) {
            val msg = EngineScriptDownloader.extractJsonErrorMessage(text) ?: text.take(240)
            throw BusinessException("执行预置数据查询失败 (HTTP ${resp.statusCode}): $msg")
        }
        if (text.isEmpty()) {
            throw BusinessException("平台返回预置数据查询结果为空")
        }
        val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return
        val code = obj.get("code")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString
        if (code != null && code !in setOf("200", "0", "success", "ok") &&
            (!obj.has("data") || obj.get("data").isJsonNull)
        ) {
            val msg = EngineScriptDownloader.extractJsonErrorMessage(text) ?: "错误码 $code"
            throw BusinessException("平台预置数据抽取返回错误: $msg")
        }
    }

    internal fun sniffMetadataFileExtension(resp: BipHttpClient.BinaryResponse): String {
        if (EngineScriptDownloader.isZipBytes(resp.body)) return "zip"
        val ct = resp.contentType.lowercase()
        val head = resp.bodyAsUtf8().trimStart()
        return when {
            ct.contains("xml") || head.startsWith("<") -> "xml"
            ct.contains("json") || head.startsWith("{") || head.startsWith("[") -> "json"
            ct.contains("sql") -> "sql"
            else -> "dat"
        }
    }

    internal fun sanitizeFileName(raw: String): String {
        return raw.trim()
            .replace(Regex("[^a-zA-Z0-9._-]+"), "_")
            .trim('_')
            .ifEmpty { "artifact" }
    }

    private fun requireOrigin(workbenchOrigin: String): String {
        val origin = BipEndpointResolver.normalizeOrigin(workbenchOrigin)
        if (origin.isBlank()) {
            throw BusinessException("工作台地址不能为空")
        }
        return origin
    }

    private fun requireProjectOrigin(project: Project): String {
        val origin = BipProjectSettings.getInstance(project).effectiveWorkbenchOrigin(project)
        if (origin.isBlank()) {
            throw BusinessException("请先在「Tools -> Yon DevTools -> YonBIP 旗舰版」中配置旗舰版工作台地址")
        }
        return origin
    }

    private fun refreshVfs(path: Path) {
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)?.refresh(true, true)
    }
}
