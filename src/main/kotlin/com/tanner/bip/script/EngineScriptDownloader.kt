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
        val count = extractAndReplaceTargetSafely(
            zipBytes = response.body,
            targetDirectory = targetDirectory,
            workspaceRoot = YonDevToolsPaths.projectRoot(project),
            projectCode = projectCode,
            cleanExistingTarget = cleanExistingTarget
        )
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(targetDirectory)?.refresh(true, true)
        return count
    }

    /**
     * Validates archive integrity and extracts all entries into an isolated sibling temporary directory BEFORE
     * touching [targetDirectory], guaranteeing that truncated/corrupt responses or Zip-Slip errors never wipe out
     * or partially overwrite the user's existing engine script directory.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun extractAndReplaceTargetSafely(
        zipBytes: ByteArray,
        targetDirectory: Path,
        workspaceRoot: Path? = null,
        projectCode: String? = null,
        cleanExistingTarget: Boolean = false
    ): Int {
        validateCompleteZipArchiveOrThrow(zipBytes)
        val normalizedTarget = targetDirectory.toAbsolutePath().normalize()
        if (cleanExistingTarget) {
            verifySafeToCleanEngineScriptDirectory(normalizedTarget, workspaceRoot)
        }

        val stagingParent = normalizedTarget.parent
            ?: throw BusinessException("无效的目标目录: $targetDirectory")
        Files.createDirectories(stagingParent)
        val tempExtractDir = Files.createTempDirectory(
            stagingParent,
            ".${normalizedTarget.fileName}-extract-"
        )
        var backupDir: Path? = null
        try {
            val extractedCount = extractZipSafely(
                zipBytes = zipBytes,
                targetDirectory = tempExtractDir,
                projectCode = projectCode,
                logicalTargetDirectory = normalizedTarget
            )
            val validPayloadCount = countValidScriptPayloadFiles(tempExtractDir)
            if (extractedCount <= 0 || validPayloadCount <= 0) {
                throw BusinessException("下载的平台脚本 ZIP 包不包含有效脚本文件（仅含空文件、占位符或系统文件），已中止替换以保护本地已有脚本")
            }
            val count = validPayloadCount
            if (cleanExistingTarget) {
                if (normalizedTarget.exists()) {
                    val candidateBackup = stagingParent.resolve(
                        ".${normalizedTarget.fileName}-bak-${System.nanoTime()}"
                    )
                    Files.move(normalizedTarget, candidateBackup, StandardCopyOption.REPLACE_EXISTING)
                    backupDir = candidateBackup
                }
                try {
                    Files.move(tempExtractDir, normalizedTarget, StandardCopyOption.REPLACE_EXISTING)
                } catch (moveErr: Exception) {
                    // Roll back previous directory if final swap failed
                    if (backupDir != null && backupDir.exists() && !normalizedTarget.exists()) {
                        runCatching { Files.move(backupDir, normalizedTarget, StandardCopyOption.REPLACE_EXISTING) }
                    }
                    throw BusinessException("替换脚本目录失败: ${moveErr.message}", moveErr)
                }
                backupDir?.let { YonDevToolsPaths.deleteRecursivelyQuietly(it) }
            } else {
                Files.createDirectories(normalizedTarget)
                mergeExtractedDirectory(tempExtractDir, normalizedTarget)
            }
            return count
        } finally {
            if (tempExtractDir.exists()) {
                YonDevToolsPaths.deleteRecursivelyQuietly(tempExtractDir)
            }
        }
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun cleanEngineScriptDirectorySafely(targetDirectory: Path, workspaceRoot: Path?) {
        if (!targetDirectory.exists()) return
        val realOrNormTarget = verifySafeToCleanEngineScriptDirectory(targetDirectory, workspaceRoot)
        YonDevToolsPaths.deleteRecursivelyQuietly(realOrNormTarget)
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun verifySafeToCleanEngineScriptDirectory(targetDirectory: Path, workspaceRoot: Path?): Path {
        val realOrNormTarget = if (targetDirectory.exists()) {
            runCatching { targetDirectory.toRealPath() }
                .getOrElse { targetDirectory.toAbsolutePath().normalize() }
        } else {
            targetDirectory.toAbsolutePath().normalize()
        }
        if (workspaceRoot != null) {
            val realOrNormRoot = runCatching { workspaceRoot.toRealPath() }
                .getOrElse { workspaceRoot.toAbsolutePath().normalize() }
            if (realOrNormTarget == realOrNormRoot || realOrNormRoot.startsWith(realOrNormTarget)) {
                throw BusinessException("拒绝清理工程根目录或其上级目录: $targetDirectory")
            }
        }
        if (realOrNormTarget.exists() && (
                realOrNormTarget.resolve(".git").exists() ||
                    realOrNormTarget.resolve("pom.xml").exists() ||
                    realOrNormTarget.resolve("package.json").exists()
                )
        ) {
            throw BusinessException("目标目录包含源码工程标识 (.git / pom.xml / package.json)，已中止自动清理: $targetDirectory")
        }
        return realOrNormTarget
    }

    private fun mergeExtractedDirectory(sourceDir: Path, targetDir: Path) {
        Files.walkFileTree(sourceDir, object : java.nio.file.SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(
                dir: Path,
                attrs: java.nio.file.attribute.BasicFileAttributes
            ): java.nio.file.FileVisitResult {
                val rel = sourceDir.relativize(dir)
                Files.createDirectories(targetDir.resolve(rel))
                return java.nio.file.FileVisitResult.CONTINUE
            }

            override fun visitFile(
                file: Path,
                attrs: java.nio.file.attribute.BasicFileAttributes
            ): java.nio.file.FileVisitResult {
                val rel = sourceDir.relativize(file)
                val dest = targetDir.resolve(rel)
                Files.createDirectories(dest.parent)
                Files.move(file, dest, StandardCopyOption.REPLACE_EXISTING)
                return java.nio.file.FileVisitResult.CONTINUE
            }
        })
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun validateZipResponseOrThrow(response: BipHttpClient.BinaryResponse) {
        if (response.statusCode in 200..299 && isZipBytes(response.body)) {
            validateCompleteZipArchiveOrThrow(response.body)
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

    /**
     * Verifies both the central directory EOCD trailer (`PK\x05\x06`) and full stream decompression via `ZipFile`,
     * catching truncated HTTP responses and corrupted DEFLATE entries before any target files are modified.
     */
    @JvmStatic
    @Throws(BusinessException::class)
    fun validateCompleteZipArchiveOrThrow(zipBytes: ByteArray) {
        if (!isZipBytes(zipBytes) || !hasZipEndOfCentralDirectory(zipBytes)) {
            throw BusinessException("下载的脚本 ZIP 归档不完整或已被截断（缺少中央目录结束记录 EOCD）")
        }
        val probeFile = Files.createTempFile("yon-script-verify-", ".zip")
        try {
            Files.write(probeFile, zipBytes)
            java.util.zip.ZipFile(probeFile.toFile(), StandardCharsets.UTF_8).use { zf ->
                val entries = zf.entries()
                val buf = ByteArray(8192)
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (!entry.isDirectory) {
                        zf.getInputStream(entry).use { stream ->
                            while (stream.read(buf) >= 0) {
                                // drain entry to verify CRC and DEFLATE stream integrity
                            }
                        }
                    }
                }
            }
        } catch (e: BusinessException) {
            throw e
        } catch (e: Exception) {
            throw BusinessException("脚本 ZIP 归档损坏或校验失败: ${e.message ?: e.javaClass.simpleName}", e)
        } finally {
            runCatching { Files.deleteIfExists(probeFile) }
        }
    }

    internal fun hasZipEndOfCentralDirectory(bytes: ByteArray): Boolean {
        if (bytes.size < 22) return false
        val minOffset = maxOf(0, bytes.size - 65557)
        for (i in (bytes.size - 22) downTo minOffset) {
            if ((bytes[i].toInt() and 0xFF) == 0x50 &&
                (bytes[i + 1].toInt() and 0xFF) == 0x4B &&
                (bytes[i + 2].toInt() and 0xFF) == 0x05 &&
                (bytes[i + 3].toInt() and 0xFF) == 0x06
            ) {
                val commentLen = ((bytes[i + 20].toInt() and 0xFF)) or ((bytes[i + 21].toInt() and 0xFF) shl 8)
                if (i + 22 + commentLen <= bytes.size) {
                    return true
                }
            }
        }
        return false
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
        projectCode: String? = null,
        logicalTargetDirectory: Path? = null
    ): Int {
        val normalizedTarget = targetDirectory.toAbsolutePath().normalize()
        val effectiveLogicalTarget = (logicalTargetDirectory ?: targetDirectory).toAbsolutePath().normalize()
        Files.createDirectories(normalizedTarget)
        val wrapperPrefixToStrip = detectRedundantWrapperPrefix(zipBytes, effectiveLogicalTarget, projectCode)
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
                if (cleanEntryName.isEmpty() || isIgnoredSystemZipEntry(cleanEntryName)) {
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

    private val IGNORED_OS_JUNK_FILES = setOf(
        ".DS_Store",
        "Thumbs.db",
        "desktop.ini"
    )

    private val PLACEHOLDER_FILES = setOf(
        ".gitkeep",
        ".keep",
        ".placeholder",
        "README.md"
    )

    private val VALID_SCRIPT_EXTENSIONS = setOf(
        ".sql", ".xml", ".json", ".yaml", ".yml", ".properties", ".csv", ".dml", ".ddl", ".txt", ".zip", ".jar"
    )

    private fun isIgnoredSystemZipEntry(cleanEntryName: String): Boolean {
        val norm = cleanEntryName.trimStart('/')
        if (norm == "__MACOSX" || norm.startsWith("__MACOSX/")) return true
        val fileName = norm.substringAfterLast('/')
        return fileName in IGNORED_OS_JUNK_FILES || fileName.startsWith("._")
    }

    @JvmStatic
    fun countValidScriptPayloadFiles(rootDir: Path): Int {
        if (!Files.isDirectory(rootDir)) return 0
        var validCount = 0
        Files.walkFileTree(rootDir, object : java.nio.file.SimpleFileVisitor<Path>() {
            override fun visitFile(
                file: Path,
                attrs: java.nio.file.attribute.BasicFileAttributes
            ): java.nio.file.FileVisitResult {
                if (!attrs.isRegularFile || attrs.size() <= 0L) {
                    return java.nio.file.FileVisitResult.CONTINUE
                }
                val relSlash = rootDir.relativize(file).toString().replace('\\', '/')
                if (isIgnoredSystemZipEntry(relSlash)) {
                    return java.nio.file.FileVisitResult.CONTINUE
                }
                val fileName = file.fileName?.toString().orEmpty()
                if (fileName in PLACEHOLDER_FILES || fileName.startsWith(".")) {
                    return java.nio.file.FileVisitResult.CONTINUE
                }
                val lowerName = fileName.lowercase()
                val hasSupportedExt = VALID_SCRIPT_EXTENSIONS.any { lowerName.endsWith(it) }
                if (!hasSupportedExt) {
                    return java.nio.file.FileVisitResult.CONTINUE
                }
                val isBinaryExt = lowerName.endsWith(".zip") || lowerName.endsWith(".jar")
                if (!isBinaryExt) {
                    val content = runCatching { Files.readString(file, StandardCharsets.UTF_8) }.getOrNull()
                    if (content != null && content.isBlank()) {
                        return java.nio.file.FileVisitResult.CONTINUE
                    }
                }
                validCount++
                return java.nio.file.FileVisitResult.CONTINUE
            }
        })
        return validCount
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
