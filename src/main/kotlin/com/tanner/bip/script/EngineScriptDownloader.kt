package com.tanner.bip.script

import com.google.gson.JsonParser
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.tanner.base.BusinessException
import com.tanner.base.YonDevToolsPaths
import com.tanner.bip.client.BipEndpointResolver
import com.tanner.bip.client.BipHttpClient
import com.tanner.bip.config.BipProjectSettings
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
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

    /**
     * Aligned with official YonCode: prefers `yonbuilder.json` (`pkgCode || code`), falling back to
     * the workspace folder basename when no `yonbuilder.json` is present.
     */
    @JvmStatic
    fun resolveDefaultProjectCode(workspaceRoot: Path): String {
        return detectProjectCode(workspaceRoot)
            ?: workspaceRoot.toAbsolutePath().normalize().fileName?.toString().orEmpty()
    }

    /**
     * Official YonCode places the downloaded YonBuilder engine script module at `<workspace>/<pkgCode>-scripts`
     * (parallel to `<pkgCode>-be` and `<pkgCode>-fe`), containing `module.xml` (`service_type=sql`) and `scripts/db/`.
     */
    @JvmStatic
    fun defaultEngineScriptModuleDir(workspaceRoot: Path, projectCode: String?): Path {
        val cleanCode = projectCode?.trim().orEmpty()
        if (cleanCode.isNotEmpty()) {
            return workspaceRoot.resolve("$cleanCode-scripts")
        }
        val detected = detectProjectCode(workspaceRoot)
        if (!detected.isNullOrBlank()) {
            return workspaceRoot.resolve("$detected-scripts")
        }
        return YonDevToolsPaths.defaultScriptsDir(workspaceRoot)
    }

    /**
     * Resolves the initial output directory for Tab 1 (YonBuilder Engine Scripts), automatically upgrading
     * legacy `<workspace>/scripts` saved paths to official YonCode's `<workspace>/<pkgCode>-scripts`.
     */
    @JvmStatic
    fun resolveInitialEngineOutputDir(
        workspaceRoot: Path,
        detectedPkgCode: String?,
        savedDir: String?
    ): Path {
        val officialDefault = defaultEngineScriptModuleDir(workspaceRoot, detectedPkgCode)
        val trimmedSaved = savedDir?.trim().orEmpty()
        if (trimmedSaved.isEmpty()) {
            return officialDefault
        }
        val parsedSaved = runCatching { Paths.get(trimmedSaved).toAbsolutePath().normalize() }.getOrNull()
            ?: return officialDefault
        val legacyGenericScripts = YonDevToolsPaths.defaultScriptsDir(workspaceRoot).toAbsolutePath().normalize()
        if (!detectedPkgCode.isNullOrBlank() && parsedSaved == legacyGenericScripts) {
            return officialDefault
        }
        return Paths.get(trimmedSaved)
    }

    /**
     * Resolves the active scripts directory in [workspaceRoot], preferring official YonCode's
     * `<workspace>/<pkgCode>-scripts` layout when present, or `<workspace>/scripts` otherwise.
     */
    @JvmStatic
    fun resolveWorkspaceScriptsDir(workspaceRoot: Path): Path {
        val pkgCode = detectProjectCode(workspaceRoot)
        if (!pkgCode.isNullOrBlank()) {
            val yoncodeScriptsDir = workspaceRoot.resolve("$pkgCode-scripts")
            if (yoncodeScriptsDir.isDirectory()) {
                return yoncodeScriptsDir
            }
        }
        if (workspaceRoot.exists() && workspaceRoot.isDirectory()) {
            val existingDashScripts = runCatching {
                Files.list(workspaceRoot).use { stream ->
                    stream.filter { it.isDirectory() && it.fileName.toString().endsWith("-scripts") }
                        .sorted()
                        .findFirst()
                        .orElse(null)
                }
            }.getOrNull()
            if (existingDashScripts != null) {
                return existingDashScripts
            }
        }
        return YonDevToolsPaths.defaultScriptsDir(workspaceRoot)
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
    @JvmOverloads
    @Throws(BusinessException::class)
    fun downloadAndExtract(
        project: Project,
        projectCode: String,
        targetDirectory: Path,
        cleanExistingTarget: Boolean = false
    ): Int {
        val settings = BipProjectSettings.getInstance(project)
        settings.hydrateFromVsCodeIfMissing(project)
        val origin = settings.effectiveWorkbenchOrigin(project)
        if (origin.isBlank()) {
            throw BusinessException("请先在「Tools -> Yon DevTools -> YonBIP 旗舰版」中配置旗舰版工作台地址")
        }
        val url = buildDownloadUrl(origin, projectCode)

        // Aligned with official YonCode (`useToken: true` on `/iuap-apcom-migration/project/git_upload/yds/download`):
        // always authenticate via workbench session cookie (`yht_access_token` + tenant context), never AK/SK.
        val response = BipHttpClient.getBytesWithCookie(
            project = project,
            rawUrl = url,
            originUrl = origin,
            extraHeaders = mapOf("Content-Type" to "application/zip")
        )
        validateZipResponseOrThrow(response)
        if (cleanExistingTarget) {
            cleanEngineScriptDirectorySafely(targetDirectory, YonDevToolsPaths.projectRoot(project))
        }
        val count = extractZipSafely(response.body, targetDirectory, projectCode)
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(targetDirectory)?.refresh(true, true)
        return count
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun cleanEngineScriptDirectorySafely(targetDirectory: Path, workspaceRoot: Path?) {
        if (!targetDirectory.exists()) return
        val realOrNormTarget = runCatching { targetDirectory.toRealPath() }
            .getOrElse { targetDirectory.toAbsolutePath().normalize() }
        if (workspaceRoot != null) {
            val realOrNormRoot = runCatching { workspaceRoot.toRealPath() }
                .getOrElse { workspaceRoot.toAbsolutePath().normalize() }
            if (realOrNormTarget == realOrNormRoot || realOrNormRoot.startsWith(realOrNormTarget)) {
                throw BusinessException("拒绝清理工程根目录或其上级目录: $targetDirectory")
            }
        }
        if (realOrNormTarget.resolve(".git").exists() ||
            realOrNormTarget.resolve("pom.xml").exists() ||
            realOrNormTarget.resolve("package.json").exists()
        ) {
            throw BusinessException("目标目录包含源码工程标识 (.git / pom.xml / package.json)，已中止自动清理: $targetDirectory")
        }
        YonDevToolsPaths.deleteRecursivelyQuietly(realOrNormTarget)
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun validateZipResponseOrThrow(response: BipHttpClient.BinaryResponse) {
        if (response.statusCode in 200..299 && isZipBytes(response.body)) {
            return
        }
        val bodyText = response.bodyAsUtf8().trim()
        if (response.statusCode == 401 || response.statusCode == 403 || isHtmlLoginResponse(response.contentType, bodyText)) {
            throw BusinessException(
                "工作台登录会话 (yht_access_token) 已失效或未登录，请重新通过「打开联调工作台 (Chrome)」登录后再下载脚本"
            )
        }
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
    @JvmOverloads
    @Throws(BusinessException::class)
    fun extractZipSafely(
        zipBytes: ByteArray,
        targetDirectory: Path,
        projectCode: String? = null
    ): Int {
        val normalizedTarget = targetDirectory.toAbsolutePath().normalize()
        Files.createDirectories(normalizedTarget)
        val wrapperPrefixToStrip = detectRedundantWrapperPrefix(zipBytes, normalizedTarget, projectCode)
        var extractedFiles = 0

        ZipInputStream(ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                var cleanEntryName = entry.name.replace('\\', '/').trimStart('/')
                if (wrapperPrefixToStrip != null) {
                    cleanEntryName = when {
                        cleanEntryName.equals(wrapperPrefixToStrip, ignoreCase = true) ||
                            cleanEntryName.equals("$wrapperPrefixToStrip/", ignoreCase = true) -> ""
                        cleanEntryName.startsWith("$wrapperPrefixToStrip/", ignoreCase = true) ->
                            cleanEntryName.substring(wrapperPrefixToStrip.length + 1)
                        else -> cleanEntryName
                    }
                }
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

    /**
     * Official `/iuap-apcom-migration/project/git_upload/yds/download` archives scripts under a top-level
     * `<pkgCode>-scripts/` folder inside `db.zip`. When extracting into `<project>/scripts` or
     * `<project>/<pkgCode>-scripts`, strip that single wrapper directory so YPR top-level folders
     * (`db/`, `0270_iuap_metadata/`, etc.) land directly inside [normalizedTarget].
     */
    private fun detectRedundantWrapperPrefix(
        zipBytes: ByteArray,
        normalizedTarget: Path,
        projectCode: String?
    ): String? {
        val allowedWrapperNames = linkedSetOf("scripts")
        val cleanCode = projectCode?.trim().orEmpty()
        if (cleanCode.isNotEmpty()) {
            allowedWrapperNames.add("$cleanCode-scripts".lowercase())
        }
        val targetName = normalizedTarget.fileName?.toString()?.trim().orEmpty()
        if (targetName.endsWith("-scripts", ignoreCase = true)) {
            allowedWrapperNames.add(targetName.lowercase())
        }

        var commonRoot: String? = null
        var hasContent = false
        ZipInputStream(ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val clean = entry.name.replace('\\', '/').trim('/')
                zis.closeEntry()
                if (clean.isEmpty()) continue
                val slashIdx = clean.indexOf('/')
                if (slashIdx < 0) {
                    if (!entry.isDirectory) {
                        // A root-level file exists outside any wrapper directory -> do not strip
                        return null
                    }
                    val dirName = clean
                    if (commonRoot == null) {
                        commonRoot = dirName
                    } else if (!commonRoot.equals(dirName, ignoreCase = true)) {
                        return null
                    }
                } else {
                    val firstSegment = clean.substring(0, slashIdx)
                    hasContent = true
                    if (commonRoot == null) {
                        commonRoot = firstSegment
                    } else if (!commonRoot.equals(firstSegment, ignoreCase = true)) {
                        return null
                    }
                }
            }
        }
        val detected = commonRoot ?: return null
        return if (hasContent && detected.lowercase() in allowedWrapperNames) detected else null
    }

    internal fun extractJsonErrorMessage(bodyText: String): String? {
        if (!bodyText.startsWith("{")) return null
        return try {
            val obj = JsonParser.parseString(bodyText).asJsonObject
            listOf("detailMsg", "message", "msg", "error", "detailMessage")
                .firstNotNullOfOrNull { key ->
                    obj.get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString?.trim()
                        ?.takeIf { it.isNotEmpty() }
                }
        } catch (_: Exception) {
            null
        }
    }

    private fun isHtmlLoginResponse(contentType: String, bodyText: String): Boolean {
        val ct = contentType.lowercase()
        if (ct.contains("text/html")) return true
        return bodyText.startsWith("<!DOCTYPE html", ignoreCase = true) ||
            bodyText.startsWith("<html", ignoreCase = true)
    }

    private fun parseProjectCodeFromJsonFile(path: Path): String? {
        return runCatching {
            parseProjectCodeFromJson(Files.readString(path, StandardCharsets.UTF_8))
        }.getOrNull()
    }
}
