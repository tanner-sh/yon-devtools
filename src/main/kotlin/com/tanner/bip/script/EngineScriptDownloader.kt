package com.tanner.bip.script

import com.google.gson.JsonParser
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.tanner.base.BusinessException
import com.tanner.bip.client.BipEndpointResolver
import com.tanner.bip.client.BipHttpClient
import com.tanner.bip.config.BipProjectSettings
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.ZipInputStream
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * Downloads and extracts YonBuilder application engine full script packages (`yonbuilder.json` -> `pkgCode`).
 */
object EngineScriptDownloader {

    const val YONBUILDER_JSON: String = "yonbuilder.json"

    @JvmStatic
    fun detectProjectCode(workspaceRoot: Path): String? {
        if (!workspaceRoot.exists() || !workspaceRoot.isDirectory()) {
            return null
        }
        val candidates = mutableListOf<Path>()
        candidates.add(workspaceRoot.resolve(YONBUILDER_JSON))
        runCatching {
            Files.list(workspaceRoot).use { stream ->
                stream.filter { it.isDirectory() }
                    .sorted()
                    .forEach { sub -> candidates.add(sub.resolve(YONBUILDER_JSON)) }
            }
        }
        for (file in candidates) {
            if (file.isRegularFile()) {
                val parsed = parseProjectCodeFromJsonFile(file)
                if (!parsed.isNullOrBlank()) {
                    return parsed
                }
            }
        }
        return null
    }

    @JvmStatic
    fun parseProjectCodeFromJson(jsonContent: String): String? {
        return try {
            val obj = JsonParser.parseString(jsonContent).asJsonObject
            val pkgCode = obj.get("pkgCode")?.takeIf { !it.isJsonNull }?.asString?.trim()
            if (!pkgCode.isNullOrEmpty()) return pkgCode
            val code = obj.get("code")?.takeIf { !it.isJsonNull }?.asString?.trim()
            code?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    @JvmStatic
    fun buildDownloadUrl(workbenchOrigin: String, projectCode: String): String {
        val origin = BipEndpointResolver.normalizeOrigin(workbenchOrigin)
        if (origin.isBlank()) {
            throw BusinessException("工作台地址不能为空")
        }
        val code = projectCode.trim()
        if (code.isEmpty()) {
            throw BusinessException("应用工程编码 (pkgCode) 不能为空")
        }
        val encoded = URLEncoder.encode(code, StandardCharsets.UTF_8)
        return "$origin/iuap-apcom-migration/project/git_upload/yds/download?projectCode=$encoded"
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun downloadAndExtract(
        project: Project,
        projectCode: String,
        targetDirectory: Path
    ): Int {
        val settings = BipProjectSettings.getInstance(project)
        settings.hydrateFromVsCodeIfMissing(project)
        val origin = settings.effectiveWorkbenchOrigin(project)
        if (origin.isBlank()) {
            throw BusinessException("请先在「Tools -> Yon DevTools -> YonBIP 旗舰版」中配置旗舰版工作台地址")
        }
        val url = buildDownloadUrl(origin, projectCode)

        val response = tryDownloadWithAkSkOrCookieFallback(project, url, origin)
        validateZipResponseOrThrow(response)
        val count = extractZipSafely(response.body, targetDirectory)
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(targetDirectory)?.refresh(true, true)
        return count
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun validateZipResponseOrThrow(response: BipHttpClient.BinaryResponse) {
        if (response.statusCode in 200..299 && isZipBytes(response.body)) {
            return
        }
        val bodyText = response.bodyAsUtf8().trim()
        val parsedMsg = extractJsonErrorMessage(bodyText)
        if (!parsedMsg.isNullOrBlank()) {
            throw BusinessException("下载平台脚本失败: $parsedMsg")
        }
        if (response.statusCode !in 200..299) {
            throw BusinessException("下载平台脚本失败 (HTTP ${response.statusCode}): ${bodyText.take(240)}")
        }
        throw BusinessException("平台未返回有效的 ZIP 脚本包: ${bodyText.take(240).ifEmpty { "空响应" }}")
    }

    @JvmStatic
    fun isZipBytes(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        // PK\x03\x04 (non-empty zip) or PK\x05\x06 (empty zip central dir)
        return b0 == 0x50 && b1 == 0x4B &&
            ((b2 == 0x03 && b3 == 0x04) || (b2 == 0x05 && b3 == 0x06))
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun extractZipSafely(zipBytes: ByteArray, targetDirectory: Path): Int {
        val normalizedTarget = targetDirectory.toAbsolutePath().normalize()
        Files.createDirectories(normalizedTarget)
        var extractedFiles = 0

        ZipInputStream(ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val cleanEntryName = entry.name.replace('\\', '/').trimStart('/')
                if (cleanEntryName.isEmpty()) {
                    zis.closeEntry()
                    continue
                }
                val outPath = normalizedTarget.resolve(cleanEntryName).normalize()
                if (!outPath.startsWith(normalizedTarget)) {
                    throw BusinessException("检测到非法 ZIP 路径穿越条目，已中止解压: ${entry.name}")
                }
                if (entry.isDirectory) {
                    Files.createDirectories(outPath)
                } else {
                    outPath.parent?.let { Files.createDirectories(it) }
                    Files.copy(zis, outPath, StandardCopyOption.REPLACE_EXISTING)
                    extractedFiles++
                }
                zis.closeEntry()
            }
        }
        return extractedFiles
    }

    internal fun extractJsonErrorMessage(bodyText: String): String? {
        if (!bodyText.startsWith("{")) return null
        return try {
            val obj = JsonParser.parseString(bodyText).asJsonObject
            listOf("message", "msg", "error", "detailMessage")
                .firstNotNullOfOrNull { key ->
                    obj.get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString?.trim()
                        ?.takeIf { it.isNotEmpty() }
                }
        } catch (_: Exception) {
            null
        }
    }

    private fun tryDownloadWithAkSkOrCookieFallback(
        project: Project,
        url: String,
        origin: String
    ): BipHttpClient.BinaryResponse {
        val settings = BipProjectSettings.getInstance(project)
        val hasAk = settings.state.accessKey.isNotBlank()
        if (hasAk) {
            val akResp = runCatching { BipHttpClient.downloadBytesWithAkSk(project, url) }.getOrNull()
            if (akResp != null && akResp.statusCode in 200..299 && isZipBytes(akResp.body)) {
                return akResp
            }
            val cookieResp = runCatching { BipHttpClient.getBytesWithCookie(project, url, origin) }.getOrNull()
            if (cookieResp != null) {
                return cookieResp
            }
            if (akResp != null) {
                return akResp
            }
        }
        return BipHttpClient.getBytesWithCookie(project, url, origin)
    }

    private fun parseProjectCodeFromJsonFile(path: Path): String? {
        return runCatching {
            parseProjectCodeFromJson(Files.readString(path, StandardCharsets.UTF_8))
        }.getOrNull()
    }
}
