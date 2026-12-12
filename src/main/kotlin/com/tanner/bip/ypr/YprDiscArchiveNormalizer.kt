package com.tanner.bip.ypr

import com.google.gson.GsonBuilder
import com.intellij.openapi.progress.ProgressIndicator
import com.tanner.base.BusinessException
import com.tanner.bip.client.BipEndpointResolver
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermission
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * Post-build normalizer for YonBIP Flagship YPR discs and patches (`Product` & `Patch`) across
 * R6 (`V3.R6_2407`), V5 (`5.0.2507`), and V6 (`6.0.2605`).
 *
 * Ensures every archive produced by `iuap-ypr-ctl-v2` meets platform-installer specifications:
 * 1. Normalizes archive entry POSIX permissions to `0755` (`drwxr-xr-x`).
 * 2. Purges stray Maven `_disabled_` / `_remote.repositories` / `.DS_Store` files.
 * 3. Cleans `sql` microservice dummy artifacts and flattens any nested `db/<mod>/db/`.
 * 4. Injects per-application `resources/conf/yms.json` (`[{"treeVo": ...}]` from `generate/ymsjson`).
 * 5. Enriches `Product` & `Application` `ypr.xml`, generates `Product/.index/<pkg>.json`, `README.md`, `resources/redis/`,
 *    V6 `ypr_{zh_CN,en_US,zh_TW}.xml` (`needMultilang=true`), and V6 dot-delimited package name (`<code>_<showVersion>.<serialNum>.tar.gz`).
 */
object YprDiscArchiveNormalizer {

    private const val TAR_BLOCK_SIZE: Int = 512
    private const val DEFAULT_POSIX_MODE: Int = 493 // 0755 octal
    private val MULTILANG_LOCALES = listOf("zh_CN", "en_US", "zh_TW")
    private val TS_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val COMPACT_GSON = GsonBuilder().disableHtmlEscaping().create()
    private val POSIX_755_PERMS = setOf(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.OWNER_EXECUTE,
        PosixFilePermission.GROUP_READ,
        PosixFilePermission.GROUP_EXECUTE,
        PosixFilePermission.OTHERS_READ,
        PosixFilePermission.OTHERS_EXECUTE
    )

    data class AppMetadataSummary(
        val code: String,
        val name: String,
        val archetype: String,
        val version: String,
        val serialNum: String,
        val ts: String,
        val appInnerDir: Path
    )

    @JvmStatic
    @JvmOverloads
    fun normalizeProducedArchives(
        producedArchives: List<Path>,
        discDirectory: Path,
        indicator: ProgressIndicator? = null,
        expectedModuleCodes: Collection<String> = emptyList()
    ): List<Path> {
        return producedArchives.map { archive ->
            indicator?.checkCanceled()
            normalizeArchive(archive, discDirectory, indicator, expectedModuleCodes)
        }
    }

    @JvmStatic
    @JvmOverloads
    fun normalizeArchive(
        archivePath: Path,
        discDirectory: Path,
        indicator: ProgressIndicator? = null,
        expectedModuleCodes: Collection<String> = emptyList()
    ): Path {
        indicator?.checkCanceled()
        val normArchive = archivePath.toAbsolutePath().normalize()
        if (!normArchive.isRegularFile()) return normArchive

        val rawPkgName = normArchive.fileName.toString().removeSuffix(".tar.gz")
        val parentDir = normArchive.parent ?: return normArchive
        val siblingBuildDir = parentDir.resolve(rawPkgName)

        val productConfig = runCatching { YprProductYamlModel.loadDiscConfig(discDirectory) }
            .getOrDefault(YprProductYamlModel.YprProductConfig())

        var tempExtractRoot: Path? = null
        try {
            // Always work inside an isolated temporary directory (copying siblingBuildDir instead of mutating it in-place)
            // so any hard-linked files in siblingBuildDir NEVER have their permissions or XML contents mutated!
            val tmp = Files.createTempDirectory("ypr-norm-")
            tempExtractRoot = tmp
            val hasValidExplodedDir = siblingBuildDir.isDirectory() && hasValidYprManifestUnder(siblingBuildDir)
            val workingBuildDir = if (hasValidExplodedDir) {
                val copiedBuildDir = tmp.resolve(requireSafeArchiveSegment(rawPkgName, "出盘构建目录名"))
                copyExplodedDirectoryUnlinked(siblingBuildDir, copiedBuildDir, indicator)
                copiedBuildDir
            } else {
                try {
                    extractTarGzToDirectory(normArchive, tmp, indicator)
                } catch (extractErr: Exception) {
                    if (extractErr is BusinessException) throw extractErr
                    throw BusinessException(
                        "制盘归档损坏或无法解压 ($normArchive): ${extractErr.message ?: extractErr.javaClass.simpleName}",
                        extractErr
                    )
                }
                val topChildren = Files.list(tmp).use { it.toList() }
                if (topChildren.size == 1 && topChildren[0].isDirectory()) topChildren[0] else tmp
            }

            indicator?.checkCanceled()
            // Validate raw input BEFORE normalization generates README.md / Product/.index / multilingual ypr_*.xml
            verifyBuildDirectoryHasBusinessPayload(workingBuildDir, rawPkgName, expectedModuleCodes)

            val canonicalPkgName = requireSafeArchiveSegment(
                normalizeExplodedBuildDirectory(
                    buildDir = workingBuildDir,
                    rawPackageName = rawPkgName,
                    discDirectory = discDirectory,
                    productConfig = productConfig
                ),
                "出盘归档包名"
            )
            verifyBuildDirectoryHasBusinessPayload(workingBuildDir, canonicalPkgName, expectedModuleCodes)
            indicator?.checkCanceled()

            val normParentDir = parentDir.toAbsolutePath().normalize()
            val targetArchive = resolveChildWithin(normParentDir, "$canonicalPkgName.tar.gz", "输出归档路径")
            val tmpOutArchive = resolveChildWithin(
                normParentDir,
                ".$canonicalPkgName.${java.util.UUID.randomUUID().toString().take(8)}.tar.gz.tmp",
                "临时归档路径"
            )
            try {
                writeDirectoryToTarGz(workingBuildDir, canonicalPkgName, tmpOutArchive, indicator)
                indicator?.checkCanceled()
                Files.move(tmpOutArchive, targetArchive, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(tmpOutArchive)
            }

            if (targetArchive.toAbsolutePath().normalize() != normArchive) {
                Files.deleteIfExists(normArchive)
            }
            applyPosix755Quietly(targetArchive)
            return targetArchive.toAbsolutePath().normalize()
        } finally {
            if (tempExtractRoot != null) {
                deleteRecursivelyQuietly(tempExtractRoot)
            }
        }
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun computeCanonicalProductPackageName(
        productCode: String,
        showVersion: String,
        serialNum: String
    ): String {
        val safeCode = requireSafeArchiveSegment(productCode, "产品编码 (productCode)")
        val safeShowVer = requireSafeArchiveSegment(showVersion, "展示版本 (showVersion)")
        val safeSerial = requireSafeArchiveSegment(serialNum, "序列号 (serialNum)")
        val delimiter = if (YprProductYamlModel.isAfter2605(safeShowVer)) "." else "_"
        return requireSafeArchiveSegment("${safeCode}_${safeShowVer}${delimiter}${safeSerial}", "出盘归档包名")
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun requireSafeArchiveSegment(raw: String?, fieldLabel: String): String {
        val trimmed = raw?.trim().orEmpty()
        if (!BipSqlModuleScanner.isValidSinglePathSegment(trimmed)) {
            throw BusinessException("非法的 $fieldLabel（禁止为空或包含路径分隔符 / '..'）: '$raw'")
        }
        return trimmed
    }

    private fun resolveChildWithin(parentDir: Path, childFileName: String, fieldLabel: String): Path {
        requireSafeArchiveSegment(childFileName, fieldLabel)
        val normParent = parentDir.toAbsolutePath().normalize()
        val resolved = normParent.resolve(childFileName).normalize()
        if (resolved.parent != normParent) {
            throw BusinessException("$fieldLabel 越界，已拒绝操作预期目录外路径: $resolved")
        }
        return resolved
    }

    private fun copyExplodedDirectoryUnlinked(
        sourceDir: Path,
        targetDir: Path,
        indicator: ProgressIndicator? = null
    ) {
        Files.createDirectories(targetDir)
        Files.walkFileTree(sourceDir, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                indicator?.checkCanceled()
                val rel = sourceDir.relativize(dir)
                Files.createDirectories(targetDir.resolve(rel))
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                indicator?.checkCanceled()
                val rel = sourceDir.relativize(file)
                val dest = targetDir.resolve(rel)
                Files.createDirectories(dest.parent)
                Files.copy(file, dest, StandardCopyOption.REPLACE_EXISTING)
                return FileVisitResult.CONTINUE
            }
        })
    }

    internal fun normalizeExplodedBuildDirectory(
        buildDir: Path,
        rawPackageName: String,
        discDirectory: Path,
        productConfig: YprProductYamlModel.YprProductConfig
    ): String {
        // 1. Purge stray Maven tracking files & macOS junk, and ensure readable POSIX permissions on disk
        purgeStrayFilesAndFixPermissions(buildDir)

        val productRoot = buildDir.resolve("Product")
        val patchRoot = buildDir.resolve("Patch")
        val appRoot = buildDir.resolve("Application")

        // Remove legacy v1 Application/.index directory (absent in official v2 discs)
        if (appRoot.resolve(".index").exists()) {
            deleteRecursivelyQuietly(appRoot.resolve(".index"))
        }

        // Locate Product or Patch ypr.xml to determine parent coordinates
        val productYprXml = findSingleYprXmlUnder(productRoot)
        val patchYprXml = if (productYprXml == null) findSingleYprXmlUnder(patchRoot) else null

        val parentType: String
        val parentCode: String
        val parentName: String
        val parentVersion: String
        val parentSerialNum: String
        val showVersion: String
        val canonicalPackageName: String

        if (productYprXml != null) {
            val doc = parseXml(productYprXml)
            val root = doc.documentElement
            parentType = "Product"
            parentCode = childText(root, "code").ifBlank { productConfig.code }
            parentName = childText(root, "name").ifBlank { productConfig.name.ifBlank { parentCode } }
            showVersion = childText(root, "showVersion").ifBlank { productConfig.showVersion }
            val expectedInner = YprProductYamlModel.computeInnerCode(
                showVersion,
                productConfig.productLineCode.ifBlank { "c" }
            )
            parentVersion = relocateProductInnerVersionIfNeeded(productYprXml, expectedInner)
            parentSerialNum = childText(root, "serialNum").ifBlank {
                rawPackageName.substringAfterLast('_').substringAfterLast('.')
            }
            canonicalPackageName = computeCanonicalProductPackageName(parentCode, showVersion, parentSerialNum)
        } else if (patchYprXml != null) {
            val doc = parseXml(patchYprXml)
            val root = doc.documentElement
            parentType = "Patch"
            parentCode = childText(root, "productCode").ifBlank {
                childText(root, "code").ifBlank { productConfig.code }
            }
            parentName = childText(root, "productName").ifBlank {
                childText(root, "name").ifBlank { productConfig.name.ifBlank { parentCode } }
            }
            showVersion = childText(root, "showVersion").ifBlank { productConfig.showVersion }
            parentVersion = childText(root, "version").ifBlank {
                YprProductYamlModel.computeInnerCode(showVersion, productConfig.productLineCode.ifBlank { "c" })
            }
            parentSerialNum = childText(root, "serialNum")
            canonicalPackageName = rawPackageName
        } else {
            throw BusinessException(
                "制盘归档缺少有效的 Product/ypr.xml 或 Patch/ypr.xml 清单，已拒绝发布空盘或损坏包: $rawPackageName"
            )
        }

        // 2. Normalize all Application/* microservices
        val ymsAppsCacheDir = discDirectory.resolve(YprArtifactCollector.LOCAL_YMS_APPS_DIR_REL)
        val appSummaries = LinkedHashMap<String, AppMetadataSummary>()
        if (appRoot.isDirectory()) {
            val appYprFiles = findAllYprXmlsUnder(appRoot)
            for (appXmlPath in appYprFiles) {
                val summary = normalizeSingleApplicationDir(
                    appXmlPath = appXmlPath,
                    ymsAppsCacheDir = ymsAppsCacheDir,
                    productConfig = productConfig,
                    parentType = parentType,
                    parentCode = parentCode,
                    parentName = parentName,
                    parentVersion = parentVersion,
                    parentSerialNum = parentSerialNum,
                    showVersion = showVersion
                )
                if (summary != null) {
                    appSummaries[summary.code] = summary
                }
            }
        }

        // 3. Normalize Product directory, ypr.xml, mulanguage XMLs, README.md, and Product/.index/<pkg>.json
        val resolvedProductYprXml = findSingleYprXmlUnder(productRoot)
        if (resolvedProductYprXml != null) {
            normalizeProductDirectoryAndMetadata(
                productRoot = productRoot,
                productYprXml = resolvedProductYprXml,
                productConfig = productConfig,
                canonicalPackageName = canonicalPackageName,
                parentCode = parentCode,
                parentName = parentName,
                parentVersion = parentVersion,
                parentSerialNum = parentSerialNum,
                showVersion = showVersion,
                appSummaries = appSummaries
            )
        }

        // Ensure any newly created metadata files also carry 0755 permissions on disk
        purgeStrayFilesAndFixPermissions(buildDir)
        return canonicalPackageName
    }

    private fun hasValidYprManifestUnder(dir: Path): Boolean {
        if (!dir.isDirectory()) return false
        return findSingleYprXmlUnder(dir.resolve("Product")) != null ||
            findSingleYprXmlUnder(dir.resolve("Patch")) != null
    }

    private val IGNORED_PAYLOAD_SYSTEM_FILES = setOf(
        ".DS_Store",
        "Thumbs.db",
        "desktop.ini",
        "_disabled_",
        "_remote.repositories",
        "resolver-status.properties"
    )

    private val ALLOWED_BUSINESS_PAYLOAD_EXTENSIONS = setOf(
        ".war", ".jar", ".zip", ".tar", ".gz",
        ".sql", ".ddl", ".dml", ".csv", ".bson",
        ".xml", ".json", ".yaml", ".yml", ".properties",
        ".js", ".mjs", ".cjs", ".css", ".html", ".htm", ".class",
        ".svg", ".png", ".jpg", ".jpeg", ".gif", ".ico", ".woff", ".woff2", ".ttf", ".eot"
    )

    private val NON_BUSINESS_DOC_PREFIXES = setOf(
        "readme", "notice", "license", "licence", "changelog", "authors", "contributing"
    )

    private fun isGeneratedProductMetadataRelativePath(relSlash: String): Boolean {
        val norm = relSlash.trimStart('/')
        if (norm.startsWith("Product/.index/")) return true
        if (norm.startsWith("Application/.index/")) return true
        if (norm.startsWith("Patch/.index/")) return true
        val fileName = norm.substringAfterLast('/')
        if (fileName in IGNORED_PAYLOAD_SYSTEM_FILES || fileName.startsWith("._")) return true
        val lower = fileName.lowercase(Locale.ROOT)
        val stem = lower.substringBeforeLast('.')
        if (lower.endsWith(".md") || lower.endsWith(".txt") || stem in NON_BUSINESS_DOC_PREFIXES) {
            return true
        }
        val isManifestOrDoc = fileName == "ypr.xml" ||
            (fileName.startsWith("ypr_") && fileName.endsWith(".xml")) ||
            fileName == "standard.xml"
        if (isManifestOrDoc && (
                norm.startsWith("Product/") ||
                    norm.startsWith("Patch/") ||
                    norm.startsWith("Application/")
                )
        ) {
            return true
        }
        return false
    }

    private fun isBusinessPayloadFile(relSlash: String, fileSize: Long): Boolean {
        if (fileSize <= 0L) return false
        val norm = relSlash.trimStart('/')
        if (isGeneratedProductMetadataRelativePath(norm)) return false
        val fileName = norm.substringAfterLast('/')
        val lower = fileName.lowercase(Locale.ROOT)
        if (ALLOWED_BUSINESS_PAYLOAD_EXTENSIONS.none { lower.endsWith(it) }) {
            return false
        }
        // Payload files inside Application/ or Product/ or Patch/ must reside under a real resources/ directory
        // (or top-level scripts/ / db/ / 0270_iuap_metadata/ directories), never as stray files next to ypr.xml.
        val isUnderAppOrProductOrPatch = norm.startsWith("Application/") ||
            norm.startsWith("Product/") ||
            norm.startsWith("Patch/")
        if (isUnderAppOrProductOrPatch && !norm.contains("/resources/")) {
            return false
        }
        // Generated Product/Patch deploy descriptors and yms.json alone are not business payload
        if ((norm.startsWith("Product/") || norm.startsWith("Patch/")) &&
            (norm.contains("/resources/deploy/") || lower == "yms.json")
        ) {
            return false
        }
        return true
    }

    private fun isArchetypeCompatiblePayload(relSlash: String, archetype: String): Boolean {
        val norm = relSlash.trimStart('/')
        val fileName = norm.substringAfterLast('/')
        val lower = fileName.lowercase(Locale.ROOT)
        if (norm.endsWith("/resources/conf/yms.json") || norm.endsWith("/resources/module/module.xml")) {
            return false
        }
        return when (archetype.trim().lowercase(Locale.ROOT)) {
            "sql" -> lower.endsWith(".sql") || lower.endsWith(".ddl") || lower.endsWith(".dml") ||
                lower == "dbdescribe.xml" || norm.contains("/resources/db/")
            "fe", "frontend", "web", "mdf", "ucf" -> lower.endsWith(".zip") || lower.endsWith(".js") ||
                lower.endsWith(".mjs") || lower.endsWith(".css") || lower.endsWith(".html") ||
                lower.endsWith(".htm") || lower.endsWith(".json")
            "yms", "be", "backend", "java" -> lower.endsWith(".war") || lower.endsWith(".jar") ||
                lower.endsWith(".class") || lower.endsWith(".sql") || lower.endsWith(".xml") ||
                lower.endsWith(".zip")
            else -> true
        }
    }

    @Throws(BusinessException::class)
    private fun verifyBuildDirectoryHasBusinessPayload(
        buildDir: Path,
        packageName: String,
        expectedModuleCodes: Collection<String>
    ) {
        val normBuild = buildDir.toAbsolutePath().normalize()
        val productYpr = findSingleYprXmlUnder(normBuild.resolve("Product"))
        val patchYpr = findSingleYprXmlUnder(normBuild.resolve("Patch"))
        if (productYpr == null && patchYpr == null) {
            throw BusinessException("制盘归档缺少有效的 Product/Patch 清单 (ypr.xml): $packageName")
        }

        val appRoot = normBuild.resolve("Application")
        var businessPayloadCount = 0
        Files.walkFileTree(normBuild, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!attrs.isRegularFile) return FileVisitResult.CONTINUE
                val rel = normBuild.relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/')
                if (isBusinessPayloadFile(rel, attrs.size())) {
                    businessPayloadCount++
                }
                return FileVisitResult.CONTINUE
            }
        })
        if (businessPayloadCount == 0) {
            throw BusinessException(
                "制盘归档 [$packageName] 仅包含清单/索引/说明文档等非业务文件，缺少有效应用或业务载荷，已拒绝发布"
            )
        }

        val cleanExpected = expectedModuleCodes.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (productYpr != null && cleanExpected.isNotEmpty()) {
            val missingModules = cleanExpected.filter { modCode ->
                val modDir = appRoot.resolve(modCode)
                if (!modDir.isDirectory()) return@filter true
                val appYpr = findSingleYprXmlUnder(modDir) ?: return@filter true
                val docRoot = runCatching { parseXml(appYpr).documentElement }.getOrNull() ?: return@filter true
                val declaredCode = childText(docRoot, "code")
                if (declaredCode.isNotBlank() && declaredCode != modCode) {
                    return@filter true
                }
                val archetype = childText(docRoot, "archetype")
                !hasNonMetadataPayloadUnder(normBuild, modDir, archetype)
            }
            if (missingModules.isNotEmpty()) {
                throw BusinessException(
                    "产品盘归档 [$packageName] 缺少本次所选模块的应用载荷（缺失: ${missingModules.joinToString(", ")}），已拒绝发布"
                )
            }
        }
    }

    private fun hasNonMetadataPayloadUnder(buildRoot: Path, dir: Path, archetype: String = ""): Boolean {
        if (!dir.isDirectory()) return false
        var found = false
        Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!attrs.isRegularFile) return FileVisitResult.CONTINUE
                val rel = buildRoot.relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/')
                if (isBusinessPayloadFile(rel, attrs.size()) && isArchetypeCompatiblePayload(rel, archetype)) {
                    found = true
                    return FileVisitResult.TERMINATE
                }
                return FileVisitResult.CONTINUE
            }
        })
        return found
    }

    private fun relocateProductInnerVersionIfNeeded(productYprXml: Path, expectedInnerVersion: String): String {
        // Path layout: Product/<code>/<innerVer>/<serialNum>/<code>_<innerVer>_<serialNum>/ypr.xml
        requireSafeArchiveSegment(expectedInnerVersion, "产品内码版本")
        val pkgDir = productYprXml.parent ?: return expectedInnerVersion
        val serialDir = pkgDir.parent ?: return expectedInnerVersion
        val verDir = serialDir.parent ?: return expectedInnerVersion
        val codeDir = verDir.parent ?: return expectedInnerVersion

        val currentVer = verDir.fileName?.toString().orEmpty()
        if (currentVer.isEmpty() || currentVer == expectedInnerVersion) {
            return expectedInnerVersion
        }
        val codeName = codeDir.fileName?.toString().orEmpty()
        val serialName = serialDir.fileName?.toString().orEmpty()
        val oldPkgName = pkgDir.fileName?.toString().orEmpty()
        val newPkgName = if (oldPkgName == "${codeName}_${currentVer}_${serialName}") {
            "${codeName}_${expectedInnerVersion}_${serialName}"
        } else {
            oldPkgName.replace("_${currentVer}_", "_${expectedInnerVersion}_")
        }

        if (newPkgName != oldPkgName) {
            val safeNewPkgDir = resolveChildWithin(serialDir, newPkgName, "产品内码包目录")
            Files.move(pkgDir, safeNewPkgDir, StandardCopyOption.REPLACE_EXISTING)
        }
        val targetVerDir = resolveChildWithin(codeDir, expectedInnerVersion, "产品内码版本目录")
        if (!targetVerDir.exists()) {
            Files.move(verDir, targetVerDir, StandardCopyOption.REPLACE_EXISTING)
        }
        return expectedInnerVersion
    }

    private fun normalizeSingleApplicationDir(
        appXmlPath: Path,
        ymsAppsCacheDir: Path,
        productConfig: YprProductYamlModel.YprProductConfig,
        parentType: String,
        parentCode: String,
        parentName: String,
        parentVersion: String,
        parentSerialNum: String,
        showVersion: String
    ): AppMetadataSummary? {
        val appInnerDir = appXmlPath.parent ?: return null
        val resourcesDir = appInnerDir.resolve("resources")
        val doc = parseXml(appXmlPath)
        val root = doc.documentElement ?: return null

        val rawCode = childText(root, "code").ifBlank {
            appInnerDir.parent?.parent?.parent?.fileName?.toString().orEmpty()
        }
        if (rawCode.isEmpty()) return null
        val code = requireSafeArchiveSegment(rawCode, "Application 编码 (ypr.xml <code>)")
        val depItem = productConfig.dependencies.firstOrNull { it.code == code }
        val name = childText(root, "name").ifBlank { depItem?.name?.ifBlank { code } ?: code }

        val normResourcesDir = resourcesDir.toAbsolutePath().normalize()
        val moduleXmlPath = normResourcesDir.resolve("module/module.xml")
        var archetype = childText(root, "archetype")
        val isSqlByModuleXml = moduleXmlPath.isRegularFile() && runCatching {
            Files.readString(moduleXmlPath, StandardCharsets.UTF_8).contains("<service_type>sql</service_type>")
        }.getOrDefault(false)

        if (archetype.isBlank()) {
            archetype = inferArchetype(code, moduleXmlPath, normResourcesDir)
        }
        val isSqlApp = archetype.equals("sql", ignoreCase = true) || isSqlByModuleXml
        if (isSqlApp) {
            archetype = "sql"
            // Official v2 SQL applications contain ONLY `resources/db/` and `resources/conf/yms.json`
            deleteRecursivelyQuietly(resolveChildWithin(normResourcesDir, code, "SQL 应用资源占位目录"))
            deleteRecursivelyQuietly(resolveChildWithin(normResourcesDir, "module", "SQL 应用模块目录"))
        }

        // Flatten accidentally nested `resources/db/<code>/db/...` -> `resources/db/...`
        flattenNestedDbDirectoryIfNeeded(normResourcesDir.resolve("db"), code)

        // Inject `resources/conf/yms.json` (`[{"treeVo": ...}]`) if prefetched for matching environment scope and not already present
        val targetConfYms = normResourcesDir.resolve("conf/yms.json")
        val cachedAppYms = resolveChildWithin(ymsAppsCacheDir, "$code.json", "YMS 应用缓存文件")
        val scopeCompatible = YprArtifactCollector.isYmsAppsCacheScopeCompatible(
            ymsAppsCacheDir,
            productConfig.ymsConfig.ymsConsoleUrl,
            productConfig.ymsConfig.ymsConsoleEnv,
            productConfig.ymsConfig.ymsConsoleTenantId
        )
        if (!targetConfYms.isRegularFile() && cachedAppYms.isRegularFile() && scopeCompatible) {
            Files.createDirectories(targetConfYms.parent)
            Files.copy(cachedAppYms, targetConfYms, StandardCopyOption.REPLACE_EXISTING)
        }

        val version = childText(root, "version").ifBlank { "1.0.0" }
        val serialNum = childText(root, "serialNum")
        val updateTime = childText(root, "updateTime").ifBlank { LocalDateTime.now().format(TS_FORMATTER) }
        val ts = childText(root, "ts").ifBlank { updateTime }

        val lineCode = productConfig.productLineCode.ifBlank { childText(root, "productLine").ifBlank { "c" } }
        val lineName = productConfig.productLine.ifBlank { childText(root, "productLineName").ifBlank { "客开产品" } }
        val domainCloud = productConfig.domainCloud.ifBlank { childText(root, "domain").ifBlank { "udm-domain" } }
        val domainCloudName = productConfig.domainCloudName.ifBlank { childText(root, "domainName").ifBlank { "客开领域" } }
        val subDomain = productConfig.domain.ifBlank { childText(root, "subDomain").ifBlank { "udm" } }
        val subDomainName = productConfig.domainName.ifBlank { childText(root, "subDomainName").ifBlank { "客开产品" } }
        val baseline = childText(root, "baseline").ifBlank { showVersion }
        val appPackageType = childText(root, "appPackageType").ifBlank { "full" }
        val pipelineCode = childText(root, "pipelineCode").ifBlank { code }

        // Preserve any extra elements (like `<merge>` or `<sqlPath>`) while writing canonical Application ypr.xml tags
        val preservedExtras = mutableListOf<Node>()
        val managedTags = setOf(
            "type", "name", "code", "archetype", "version", "serialNum", "ts",
            "parentType", "parentCode", "parentName", "parentVersion", "parentSerialNum",
            "productLine", "productLineName", "domain", "domainName", "subDomain", "subDomainName",
            "pipelineCode", "updateTime", "baseline", "appPackageType", "productCode", "productName"
        )
        val children = root.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node is Element && node.tagName !in managedTags) {
                preservedExtras.add(node.cloneNode(true))
            }
        }
        while (root.firstChild != null) {
            root.removeChild(root.firstChild)
        }

        appendTextElement(doc, root, "type", "Application")
        appendTextElement(doc, root, "name", name)
        appendTextElement(doc, root, "code", code)
        appendTextElement(doc, root, "archetype", archetype)
        appendTextElement(doc, root, "version", version)
        appendTextElement(doc, root, "serialNum", serialNum)
        appendTextElement(doc, root, "ts", ts)
        if (parentCode.isNotBlank()) {
            appendTextElement(doc, root, "parentType", parentType)
            appendTextElement(doc, root, "parentCode", parentCode)
            appendTextElement(doc, root, "parentName", parentName)
            appendTextElement(doc, root, "parentVersion", parentVersion)
            appendTextElement(doc, root, "parentSerialNum", parentSerialNum)
        }
        appendTextElement(doc, root, "productLine", lineCode)
        appendTextElement(doc, root, "productLineName", lineName)
        appendTextElement(doc, root, "domain", domainCloud)
        appendTextElement(doc, root, "domainName", domainCloudName)
        appendTextElement(doc, root, "subDomain", subDomain)
        appendTextElement(doc, root, "subDomainName", subDomainName)
        appendTextElement(doc, root, "pipelineCode", pipelineCode)
        appendTextElement(doc, root, "updateTime", updateTime)
        appendTextElement(doc, root, "baseline", baseline)
        appendTextElement(doc, root, "appPackageType", appPackageType)
        if (parentCode.isNotBlank()) {
            appendTextElement(doc, root, "productCode", parentCode)
            appendTextElement(doc, root, "productName", parentName)
        }
        for (extra in preservedExtras) {
            root.appendChild(extra)
        }

        writeXml(doc, appXmlPath)
        return AppMetadataSummary(
            code = code,
            name = name,
            archetype = archetype,
            version = version,
            serialNum = serialNum,
            ts = ts,
            appInnerDir = appInnerDir
        )
    }

    private fun flattenNestedDbDirectoryIfNeeded(dbRoot: Path, moduleCode: String) {
        if (!dbRoot.isDirectory()) return
        if (dbRoot.resolve("DBDescribe.xml").isRegularFile()) return

        val nestedModDb = dbRoot.resolve(moduleCode).resolve("db")
        val nestedDirectMod = dbRoot.resolve(moduleCode)
        val nestedSource = when {
            nestedModDb.resolve("DBDescribe.xml").isRegularFile() -> nestedModDb
            nestedDirectMod.resolve("DBDescribe.xml").isRegularFile() -> nestedDirectMod
            else -> null
        } ?: return

        val tmpCopy = dbRoot.parent.resolve(".db-flatten-tmp")
        deleteRecursivelyQuietly(tmpCopy)
        YprArtifactCollector.syncDatabaseScripts(nestedSource, tmpCopy)
        deleteRecursivelyQuietly(dbRoot)
        Files.move(tmpCopy, dbRoot, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun normalizeProductDirectoryAndMetadata(
        productRoot: Path,
        productYprXml: Path,
        productConfig: YprProductYamlModel.YprProductConfig,
        canonicalPackageName: String,
        parentCode: String,
        parentName: String,
        parentVersion: String,
        parentSerialNum: String,
        showVersion: String,
        appSummaries: Map<String, AppMetadataSummary>
    ) {
        val prodInnerDir = productYprXml.parent ?: return
        val prodResources = prodInnerDir.resolve("resources")
        Files.createDirectories(prodResources.resolve("redis"))
        Files.createDirectories(prodResources.resolve("MavenRepo"))
        // Remove v1-only unsplit Product resources (`deploy/standard.xml`, `yms.json`)
        deleteRecursivelyQuietly(prodResources.resolve("deploy"))
        Files.deleteIfExists(prodResources.resolve("yms.json"))

        val doc = parseXml(productYprXml)
        val root = doc.documentElement ?: return
        val ts = childText(root, "ts").ifBlank { LocalDateTime.now().format(TS_FORMATTER) }
        val description = productConfig.description.ifBlank {
            childText(root, "description").ifBlank { parentName.ifBlank { parentCode } }
        }
        val ymsEnv = productConfig.ymsConfig.ymsConsoleEnv.ifBlank {
            childText(root, "ymsEnv").ifBlank { "dev" }
        }
        val address = productConfig.address.ifBlank { childText(root, "address").ifBlank { "/" } }
        val lineCode = productConfig.productLineCode.ifBlank { childText(root, "productLineCode").ifBlank { "c" } }
        val linePreset = YprProductYamlModel.YprProductLinePreset.fromCode(lineCode, parentCode)
        val lineName = productConfig.productLine.ifBlank { childText(root, "productLineName").ifBlank { linePreset.lineName } }
        val domainCloud = productConfig.domainCloud.ifBlank { childText(root, "domainCloud").ifBlank { linePreset.domainCloud.ifBlank { "udm-domain" } } }
        val domainCloudName = productConfig.domainCloudName.ifBlank { childText(root, "domainCloudName").ifBlank { linePreset.domainCloudName.ifBlank { "客开领域" } } }
        val domain = productConfig.domain.ifBlank { childText(root, "domain").ifBlank { linePreset.domain.ifBlank { "udm" } } }
        val domainName = productConfig.domainName.ifBlank { childText(root, "domainName").ifBlank { linePreset.domainName.ifBlank { "客开产品" } } }

        // Collect existing dependencies in order, enriching from normalized Application summaries
        val depEntries = mutableListOf<AppMetadataSummary>()
        val seenCodes = HashSet<String>()
        val depNodes = root.getElementsByTagName("dependency")
        for (i in 0 until depNodes.length) {
            val el = depNodes.item(i) as? Element ?: continue
            val depCode = childText(el, "code")
            if (depCode.isEmpty() || !seenCodes.add(depCode)) continue
            val fromApp = appSummaries[depCode]
            if (fromApp != null) {
                depEntries.add(fromApp)
            } else {
                depEntries.add(
                    AppMetadataSummary(
                        code = depCode,
                        name = childText(el, "name").ifBlank { depCode },
                        archetype = childText(el, "archetype"),
                        version = childText(el, "version"),
                        serialNum = childText(el, "serialNum"),
                        ts = childText(el, "ts").ifBlank { ts },
                        appInnerDir = prodInnerDir
                    )
                )
            }
        }
        for ((appCode, summary) in appSummaries) {
            if (seenCodes.add(appCode)) {
                depEntries.add(summary)
            }
        }

        while (root.firstChild != null) {
            root.removeChild(root.firstChild)
        }
        appendTextElement(doc, root, "type", "Product")
        appendTextElement(doc, root, "name", parentName)
        appendTextElement(doc, root, "code", parentCode)
        appendTextElement(doc, root, "archetype", "solo")
        appendTextElement(doc, root, "version", parentVersion)
        appendTextElement(doc, root, "showVersion", showVersion)
        appendTextElement(doc, root, "serialNum", parentSerialNum)
        appendTextElement(doc, root, "description", description)
        appendTextElement(doc, root, "ts", ts)
        appendTextElement(doc, root, "ymsEnv", ymsEnv)
        appendTextElement(doc, root, "address", address)
        appendTextElement(doc, root, "domainCloud", domainCloud)
        appendTextElement(doc, root, "domainCloudName", domainCloudName)
        appendTextElement(doc, root, "domain", domain)
        appendTextElement(doc, root, "domainName", domainName)
        appendTextElement(doc, root, "productLineName", lineName)
        appendTextElement(doc, root, "productLine", lineCode)
        appendTextElement(doc, root, "productLineCode", lineCode)
        appendTextElement(doc, root, "installFlag", "true")

        val deployModeEl = doc.createElement("deploymentMode")
        val modelsEl = doc.createElement("models")
        appendTextElement(doc, modelsEl, "model", "容器云")
        appendTextElement(doc, modelsEl, "modelCode", "YKS")
        deployModeEl.appendChild(modelsEl)
        root.appendChild(deployModeEl)

        val productFormEl = doc.createElement("productForm")
        appendTextElement(doc, productFormEl, "type", "旗舰版")
        appendTextElement(doc, productFormEl, "code", "standard")
        root.appendChild(productFormEl)

        val depsContainerEl = doc.createElement("dependencies")
        depEntries.forEachIndexed { idx, dep ->
            val depEl = doc.createElement("dependency")
            appendTextElement(doc, depEl, "type", "Application")
            appendTextElement(doc, depEl, "name", dep.name)
            appendTextElement(doc, depEl, "code", dep.code)
            if (dep.archetype.isNotBlank()) {
                appendTextElement(doc, depEl, "archetype", dep.archetype)
            }
            appendTextElement(doc, depEl, "version", dep.version)
            appendTextElement(doc, depEl, "serialNum", dep.serialNum)
            appendTextElement(doc, depEl, "ts", dep.ts.ifBlank { ts })
            appendTextElement(doc, depEl, "orderBy", (idx + 1).toString())
            appendTextElement(doc, depEl, "pipelineCode", dep.code)
            depsContainerEl.appendChild(depEl)
        }
        root.appendChild(depsContainerEl)

        writeXml(doc, productYprXml)

        // V6 (`needMultilang == true`) multilingual ypr_{zh_CN,en_US,zh_TW}.xml vs V5/R6 (`needMultilang == false`)
        syncMultilangYprXmlFiles(prodInnerDir, productYprXml, productConfig)

        // README.md summary (aligned with official v2 CtlProductService.buildReadMe)
        val readmePath = prodInnerDir.resolve("README.md")
        if (!readmePath.isRegularFile()) {
            Files.writeString(
                readmePath,
                renderProductReadme(parentName, parentCode, parentSerialNum, description, depEntries),
                StandardCharsets.UTF_8
            )
        }

        // Product/.index/<canonicalPackageName>.json (aligned with official v2 YPRProductXml.buildIndex)
        val indexDir = productRoot.resolve(".index")
        deleteRecursivelyQuietly(indexDir)
        Files.createDirectories(indexDir)
        val indexJson = renderProductIndexJson(
            canonicalPackageName = canonicalPackageName,
            code = parentCode,
            name = parentName,
            description = description,
            innerVersion = parentVersion,
            showVersion = showVersion,
            serialNum = parentSerialNum,
            ts = ts,
            address = address,
            lineCode = lineCode,
            lineName = lineName,
            domainCloud = domainCloud,
            domainCloudName = domainCloudName,
            domain = domain,
            domainName = domainName,
            ymsEnv = ymsEnv,
            productConfig = productConfig
        )
        val safeIndexFile = resolveChildWithin(indexDir, "$canonicalPackageName.json", "Product .index 文件")
        Files.writeString(safeIndexFile, indexJson, StandardCharsets.UTF_8)
    }

    @Suppress("UNCHECKED_CAST")
    private fun syncMultilangYprXmlFiles(
        prodInnerDir: Path,
        productYprXml: Path,
        productConfig: YprProductYamlModel.YprProductConfig
    ) {
        if (!productConfig.needMultilang) {
            for (locale in MULTILANG_LOCALES) {
                Files.deleteIfExists(prodInnerDir.resolve("ypr_$locale.xml"))
            }
            return
        }
        val nameTranslations = productConfig.mulanguage["name"] as? Map<String, Any?> ?: emptyMap()
        val descTranslations = productConfig.mulanguage["description"] as? Map<String, Any?> ?: emptyMap()
        for (locale in MULTILANG_LOCALES) {
            val targetXml = prodInnerDir.resolve("ypr_$locale.xml")
            val doc = parseXml(productYprXml)
            val root = doc.documentElement
            val localizedName = nameTranslations[locale]?.toString()?.trim().orEmpty()
            val localizedDesc = descTranslations[locale]?.toString()?.trim().orEmpty()
            if (localizedName.isNotEmpty()) {
                setDirectChildText(root, "name", localizedName)
            }
            if (localizedDesc.isNotEmpty()) {
                setDirectChildText(root, "description", localizedDesc)
            }
            if (locale == "en_US") {
                setProductFormType(root, "Flagship")
            } else if (locale == "zh_TW") {
                setProductFormType(root, "旗艦版")
            }
            writeXml(doc, targetXml)
        }
    }

    private fun renderProductReadme(
        productName: String,
        productCode: String,
        serialNum: String,
        description: String,
        deps: List<AppMetadataSummary>
    ): String {
        return buildString {
            appendLine("### 制品信息")
            appendLine("**名称** : $productName")
            appendLine()
            appendLine("**编码** : $productCode")
            appendLine()
            appendLine("**流水号** : $serialNum")
            appendLine()
            appendLine("**描述** : $description")
            appendLine()
            appendLine("#### 包含的微服务:")
            for (dep in deps) {
                val totalBytes = directorySizeBytes(dep.appInnerDir)
                val dbBytes = directorySizeBytes(dep.appInnerDir.resolve("resources/db"))
                appendLine("+ 名称: ${dep.name}")
                appendLine("+ 编码: ${dep.code}")
                appendLine("+ 制品大小: ${formatHumanSize(totalBytes)}")
                appendLine("+ 脚本大小: ${if (dbBytes == 0L) "0" else formatHumanSize(dbBytes)}")
                appendLine("---")
            }
        }
    }

    private fun renderProductIndexJson(
        canonicalPackageName: String,
        code: String,
        name: String,
        description: String,
        innerVersion: String,
        showVersion: String,
        serialNum: String,
        ts: String,
        address: String,
        lineCode: String,
        lineName: String,
        domainCloud: String,
        domainCloudName: String,
        domain: String,
        domainName: String,
        ymsEnv: String,
        productConfig: YprProductYamlModel.YprProductConfig
    ): String {
        val (majVer, mileVer, _) = YprProductYamlModel.splitVersionAndInnerCode(showVersion, lineCode)
        val versionCode = mileVer.substringBefore('.')
        val thirdDir = "$code/$innerVersion/$serialNum"
        val innerDirRel = "$thirdDir/${code}_${innerVersion}_$serialNum"
        val rawConsoleOrigin = productConfig.ymsConfig.ymsConsoleUrl.trim()
        val normalizedOrigin = BipEndpointResolver.normalizeOrigin(rawConsoleOrigin)
        val generateYmsUrl = if (normalizedOrigin.isNotEmpty()) {
            "$normalizedOrigin/iuap-yms-manage/confcenter/web/v2/config/generate/ymsjson"
        } else {
            ""
        }

        val map = LinkedHashMap<String, Any?>()
        map["3rdDir"] = thirdDir
        map["address"] = address
        map["archetype"] = "solo"
        map["authenticationMethod"] = productConfig.ymsConfig.authenticationMethod.ifBlank { "AKAS" }
        map["autoSerialNum"] = true
        map["code"] = code
        map["deploymentMode"] = listOf(mapOf("model" to "容器云", "modelCode" to "YKS"))
        map["description"] = description
        map["dir"] = innerDirRel
        map["domain"] = domain
        map["domainCloud"] = domainCloud
        map["domainCloudName"] = domainCloudName
        map["domainName"] = domainName
        map["indexFileName"] = "$canonicalPackageName.json"
        map["installFlag"] = true
        map["majorVersion"] = majVer
        map["modelCode"] = "YKS"
        map["name"] = name
        map["needMultilang"] = productConfig.needMultilang
        map["noneYms"] = true
        map["onlyModule"] = true
        map["packageName"] = canonicalPackageName
        map["pipelineBuildPatch"] = false
        map["premises"] = false
        map["productForm"] = mapOf("code" to "standard", "type" to "旗舰版")
        map["productFormCode"] = "standard"
        map["productLine"] = lineCode
        map["productLineCode"] = lineCode
        map["productLineName"] = lineName
        map["serialNum"] = serialNum
        map["showVersion"] = showVersion
        map["ts"] = ts
        map["type"] = "Product"
        map["useCurl"] = false
        map["version"] = innerVersion
        map["versionCode"] = versionCode
        if (generateYmsUrl.isNotEmpty()) {
            map["ymsConfig"] = mapOf(
                "onlyModule" to true,
                "ymsConsoleEnv" to ymsEnv,
                "ymsConsoleUrl" to generateYmsUrl
            )
            map["ymsConsoleUrl"] = "${normalizedOrigin.trimEnd('/')}/"
        }
        map["ymsEnv"] = ymsEnv
        map["yprXmlPath"] = "Product/$innerDirRel/ypr.xml"
        return COMPACT_GSON.toJson(map)
    }

    private fun inferArchetype(code: String, moduleXmlPath: Path, resourcesDir: Path): String {
        if (moduleXmlPath.isRegularFile()) {
            val xml = runCatching { Files.readString(moduleXmlPath, StandardCharsets.UTF_8) }.getOrDefault("")
            when {
                xml.contains("<service_type>sql</service_type>") -> return "sql"
                xml.contains("<nginx_mode>mdf</nginx_mode>") -> return "mdf-fe"
                xml.contains("<nginx_mode>ucf</nginx_mode>") -> return "webhome-fe"
                xml.contains("<nginx_mode>tne") -> return "webhome-fe"
            }
        }
        val artifactDir = resourcesDir.resolve(code)
        if (artifactDir.isDirectory()) {
            val hasWar = runCatching {
                Files.list(artifactDir).use { s -> s.anyMatch { it.fileName.toString().endsWith(".war") } }
            }.getOrDefault(false)
            if (hasWar) return "yms"
            val hasZip = runCatching {
                Files.list(artifactDir).use { s -> s.anyMatch { it.fileName.toString().endsWith(".zip") } }
            }.getOrDefault(false)
            if (hasZip) {
                return if (code.startsWith("ynf-")) "webhome-fe" else "mdf-fe"
            }
        }
        return if (code.endsWith("-scripts")) "sql" else "yms"
    }

    private fun purgeStrayFilesAndFixPermissions(rootDir: Path) {
        if (!rootDir.exists()) return
        val ignoredNames = setOf("_disabled_", "_remote.repositories", "maven-metadata-local.xml", ".DS_Store")
        Files.walkFileTree(rootDir, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                applyPosix755Quietly(dir)
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val name = file.fileName?.toString().orEmpty()
                if (name in ignoredNames) {
                    Files.deleteIfExists(file)
                } else {
                    applyPosix755Quietly(file)
                }
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun applyPosix755Quietly(path: Path) {
        runCatching { Files.setPosixFilePermissions(path, POSIX_755_PERMS) }
    }

    /**
     * Pure-JDK21 POSIX.1-1988 USTAR + POSIX.1-2001 PAX `.tar.gz` writer with `0755` permissions (`uid=0, gid=0`).
     * Supports arbitrary path lengths (>255 bytes), UTF-8 filenames, and large files (>8 GiB).
     */
    @JvmStatic
    @JvmOverloads
    fun writeDirectoryToTarGz(
        sourceDirectory: Path,
        rootEntryName: String,
        targetTarGz: Path,
        indicator: ProgressIndicator? = null
    ) {
        indicator?.checkCanceled()
        val cleanRoot = rootEntryName.trim('/').ifEmpty { sourceDirectory.fileName.toString() }
        val dirs = ArrayList<Pair<String, Path>>()
        val files = ArrayList<Pair<String, Path>>()

        Files.walkFileTree(sourceDirectory, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                indicator?.checkCanceled()
                val rel = sourceDirectory.relativize(dir).toString().replace('\\', '/').trim('/')
                val entryPath = if (rel.isEmpty()) "$cleanRoot/" else "$cleanRoot/$rel/"
                dirs.add(entryPath to dir)
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                indicator?.checkCanceled()
                val name = file.fileName?.toString().orEmpty()
                if (name != ".DS_Store" && name != "_disabled_") {
                    val rel = sourceDirectory.relativize(file).toString().replace('\\', '/').trim('/')
                    if (rel.isNotEmpty()) {
                        files.add("$cleanRoot/$rel" to file)
                    }
                }
                return FileVisitResult.CONTINUE
            }
        })

        Files.createDirectories(targetTarGz.parent)
        GZIPOutputStream(BufferedOutputStream(Files.newOutputStream(targetTarGz))).use { gzos ->
            for ((dirEntryName, dirPath) in dirs) {
                indicator?.checkCanceled()
                val mtimeSec = runCatching { Files.getLastModifiedTime(dirPath).toMillis() / 1000L }
                    .getOrDefault(System.currentTimeMillis() / 1000L)
                writeTarEntry(gzos, dirEntryName, size = 0L, mtimeSec = mtimeSec, typeFlag = '5'.code.toByte(), contentFile = null, indicator = indicator)
            }
            for ((fileEntryName, filePath) in files) {
                indicator?.checkCanceled()
                val size = Files.size(filePath)
                val mtimeSec = runCatching { Files.getLastModifiedTime(filePath).toMillis() / 1000L }
                    .getOrDefault(System.currentTimeMillis() / 1000L)
                writeTarEntry(gzos, fileEntryName, size = size, mtimeSec = mtimeSec, typeFlag = '0'.code.toByte(), contentFile = filePath, indicator = indicator)
            }
            // Two 512-byte zero EOF blocks
            gzos.write(ByteArray(TAR_BLOCK_SIZE * 2))
            gzos.finish()
        }
    }

    /**
     * Pure-JDK21 `.tar.gz` extractor supporting USTAR (`prefix`+`name`), PAX (`typeflag='x'`), and GNU LongLink (`typeflag='L'`).
     */
    @JvmStatic
    @JvmOverloads
    fun extractTarGzToDirectory(
        sourceTarGz: Path,
        targetDir: Path,
        indicator: ProgressIndicator? = null
    ) {
        indicator?.checkCanceled()
        val normalizedTarget = targetDir.toAbsolutePath().normalize()
        Files.createDirectories(normalizedTarget)

        GZIPInputStream(BufferedInputStream(Files.newInputStream(sourceTarGz))).use { gzis ->
            val header = ByteArray(TAR_BLOCK_SIZE)
            var pendingLongPath: String? = null

            while (readFullyOrEof(gzis, header)) {
                indicator?.checkCanceled()
                if (header.all { it == 0.toByte() }) {
                    break
                }
                val rawName = readNullTerminatedString(header, 0, 100)
                val magic = readNullTerminatedString(header, 257, 6)
                val prefix = if (magic.startsWith("ustar")) readNullTerminatedString(header, 345, 155) else ""
                val size = parseTarSize(header, 124, 12)
                val mtimeSec = parseTarOctal(header, 136, 12)
                val typeFlag = header[156].toInt().toChar()

                when (typeFlag) {
                    'L' -> {
                        val payload = readEntryPayload(gzis, size)
                        pendingLongPath = String(payload, StandardCharsets.UTF_8).trimEnd('\u0000')
                    }
                    'x' -> {
                        val payload = readEntryPayload(gzis, size)
                        parsePaxPath(String(payload, StandardCharsets.UTF_8))?.let { pendingLongPath = it }
                    }
                    'g' -> {
                        skipEntryPayload(gzis, size)
                    }
                    else -> {
                        val fullName = pendingLongPath ?: if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName
                        pendingLongPath = null
                        val cleanRel = fullName.replace('\\', '/').trimStart('/')
                        if (cleanRel.isEmpty()) {
                            skipEntryPayload(gzis, size)
                            continue
                        }
                        val outPath = normalizedTarget.resolve(cleanRel).normalize()
                        if (!outPath.startsWith(normalizedTarget)) {
                            throw IllegalArgumentException("拒绝解压越界 Tar 条目: $fullName")
                        }
                        val isDir = typeFlag == '5' || fullName.endsWith("/")
                        if (isDir) {
                            Files.createDirectories(outPath)
                            applyPosix755Quietly(outPath)
                            skipEntryPayload(gzis, size)
                        } else {
                            Files.createDirectories(outPath.parent)
                            Files.newOutputStream(outPath).use { fos ->
                                copyExactBytes(gzis, fos, size)
                            }
                            skipPaddingBytes(gzis, size)
                            if (mtimeSec > 0L) {
                                runCatching { Files.setLastModifiedTime(outPath, FileTime.fromMillis(mtimeSec * 1000L)) }
                            }
                            applyPosix755Quietly(outPath)
                        }
                    }
                }
            }
        }
    }

    private fun writeTarEntry(
        out: OutputStream,
        entryPath: String,
        size: Long,
        mtimeSec: Long,
        typeFlag: Byte,
        contentFile: Path?,
        indicator: ProgressIndicator? = null
    ) {
        val isAscii = entryPath.all { it.code in 1..127 }
        val splitUstar = if (isAscii) trySplitUstarNameAndPrefix(entryPath) else null
        val needsPax = splitUstar == null || size > 0x1FFFFFFFFL

        if (needsPax) {
            val paxRecords = buildString {
                appendPaxRecord("path", entryPath)
                if (size > 0x1FFFFFFFFL) {
                    appendPaxRecord("size", size.toString())
                }
            }.toByteArray(StandardCharsets.UTF_8)

            val shortLabel = entryPath.trimEnd('/').substringAfterLast('/').take(60).ifEmpty { "entry" }
            val paxHeaderBlock = buildUstarHeaderBlock(
                name = "PaxHeaders.0/$shortLabel",
                prefix = "",
                mode = 420, // 0644
                size = paxRecords.size.toLong(),
                mtimeSec = mtimeSec,
                typeFlag = 'x'.code.toByte()
            )
            out.write(paxHeaderBlock)
            out.write(paxRecords)
            writePaddingZeros(out, paxRecords.size.toLong())
        }

        val (ustarName, ustarPrefix) = splitUstar ?: (truncateUtf8ToBytes(entryPath, 100) to "")
        val safeUstarSize = if (size > 0x1FFFFFFFFL) 0L else size
        val headerBlock = buildUstarHeaderBlock(
            name = ustarName,
            prefix = ustarPrefix,
            mode = DEFAULT_POSIX_MODE,
            size = safeUstarSize,
            mtimeSec = mtimeSec,
            typeFlag = typeFlag
        )
        out.write(headerBlock)

        if (contentFile != null && size > 0L) {
            var written = 0L
            Files.newInputStream(contentFile).use { input ->
                val buf = ByteArray(16384)
                while (written < size) {
                    indicator?.checkCanceled()
                    val toRead = minOf(buf.size.toLong(), size - written).toInt()
                    val r = input.read(buf, 0, toRead)
                    if (r < 0) break
                    out.write(buf, 0, r)
                    written += r
                }
            }
            if (written < size) {
                // Pad if file shrank concurrently
                var rem = size - written
                val zeros = ByteArray(4096)
                while (rem > 0) {
                    val chunk = minOf(zeros.size.toLong(), rem).toInt()
                    out.write(zeros, 0, chunk)
                    rem -= chunk
                }
            }
            writePaddingZeros(out, size)
        }
    }

    private fun trySplitUstarNameAndPrefix(path: String): Pair<String, String>? {
        val bytes = path.toByteArray(StandardCharsets.US_ASCII)
        if (bytes.size <= 100) {
            return path to ""
        }
        if (bytes.size > 256) {
            return null
        }
        // Find a '/' such that prefix <= 155 bytes and name <= 100 bytes (and non-empty)
        var slashIdx = path.indexOf('/')
        while (slashIdx > 0) {
            val prefix = path.substring(0, slashIdx)
            val name = path.substring(slashIdx + 1)
            if (prefix.length <= 155 && name.isNotEmpty() && name.length <= 100) {
                return name to prefix
            }
            slashIdx = path.indexOf('/', slashIdx + 1)
        }
        return null
    }

    private fun StringBuilder.appendPaxRecord(key: String, value: String) {
        val bodyBytesLen = "$key=$value\n".toByteArray(StandardCharsets.UTF_8).size
        var totalLen = bodyBytesLen + 3
        while (true) {
            val digits = totalLen.toString().length
            val candidate = digits + 1 + bodyBytesLen
            if (candidate == totalLen) break
            totalLen = candidate
        }
        append(totalLen).append(' ').append(key).append('=').append(value).append('\n')
    }

    private fun buildUstarHeaderBlock(
        name: String,
        prefix: String,
        mode: Int,
        size: Long,
        mtimeSec: Long,
        typeFlag: Byte
    ): ByteArray {
        val block = ByteArray(TAR_BLOCK_SIZE)
        writeStringBytes(block, 0, 100, name)
        writeOctalField(block, 100, 8, mode.toLong())
        writeOctalField(block, 108, 8, 0L) // uid = 0
        writeOctalField(block, 116, 8, 0L) // gid = 0
        writeOctalField(block, 124, 12, size)
        writeOctalField(block, 136, 12, mtimeSec.coerceAtLeast(0L))
        // Checksum placeholder: 8 ASCII spaces (0x20)
        for (i in 148 until 156) {
            block[i] = ' '.code.toByte()
        }
        block[156] = typeFlag
        // USTAR magic "ustar\0" + version "00"
        writeStringBytes(block, 257, 6, "ustar")
        block[263] = '0'.code.toByte()
        block[264] = '0'.code.toByte()
        writeOctalField(block, 329, 8, 0L) // devmajor
        writeOctalField(block, 337, 8, 0L) // devminor
        if (prefix.isNotEmpty()) {
            writeStringBytes(block, 345, 155, prefix)
        }

        var checksum = 0L
        for (b in block) {
            checksum += (b.toInt() and 0xFF)
        }
        val chkOctal = checksum.toString(8).padStart(6, '0')
        val chkBytes = chkOctal.toByteArray(StandardCharsets.US_ASCII)
        System.arraycopy(chkBytes, 0, block, 148, minOf(6, chkBytes.size))
        block[154] = 0
        block[155] = ' '.code.toByte()
        return block
    }

    private fun writeStringBytes(buf: ByteArray, offset: Int, maxLen: Int, value: String) {
        val raw = value.toByteArray(StandardCharsets.UTF_8)
        System.arraycopy(raw, 0, buf, offset, minOf(raw.size, maxLen))
    }

    private fun writeOctalField(buf: ByteArray, offset: Int, length: Int, value: Long) {
        val digitsWidth = length - 1
        val octal = value.coerceAtLeast(0L).toString(8).padStart(digitsWidth, '0')
        val bytes = octal.toByteArray(StandardCharsets.US_ASCII)
        val copyLen = minOf(bytes.size, digitsWidth)
        System.arraycopy(bytes, bytes.size - copyLen, buf, offset, copyLen)
        buf[offset + digitsWidth] = 0
    }

    private fun truncateUtf8ToBytes(value: String, maxBytes: Int): String {
        val raw = value.toByteArray(StandardCharsets.UTF_8)
        if (raw.size <= maxBytes) return value
        var end = maxBytes
        while (end > 0 && (raw[end].toInt() and 0xC0) == 0x80) {
            end--
        }
        return String(raw, 0, end, StandardCharsets.UTF_8)
    }

    private fun writePaddingZeros(out: OutputStream, size: Long) {
        val rem = (size % TAR_BLOCK_SIZE).toInt()
        if (rem != 0) {
            out.write(ByteArray(TAR_BLOCK_SIZE - rem))
        }
    }

    private fun readFullyOrEof(input: InputStream, buf: ByteArray): Boolean {
        var total = 0
        while (total < buf.size) {
            val r = input.read(buf, total, buf.size - total)
            if (r < 0) {
                return if (total == 0) false else throw EOFException("Tar 流意外截断")
            }
            total += r
        }
        return true
    }

    private fun readEntryPayload(input: InputStream, size: Long): ByteArray {
        val baos = ByteArrayOutputStream(size.toInt().coerceAtLeast(0))
        copyExactBytes(input, baos, size)
        skipPaddingBytes(input, size)
        return baos.toByteArray()
    }

    private fun copyExactBytes(input: InputStream, out: OutputStream, size: Long) {
        var remaining = size
        val buf = ByteArray(8192)
        while (remaining > 0) {
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val r = input.read(buf, 0, toRead)
            if (r < 0) throw EOFException("Tar 条目数据截断")
            out.write(buf, 0, r)
            remaining -= r
        }
    }

    private fun skipEntryPayload(input: InputStream, size: Long) {
        val rem = size % TAR_BLOCK_SIZE
        val pad = if (rem == 0L) 0L else TAR_BLOCK_SIZE - rem
        skipExact(input, size + pad)
    }

    private fun skipPaddingBytes(input: InputStream, size: Long) {
        val rem = size % TAR_BLOCK_SIZE
        if (rem != 0L) {
            skipExact(input, TAR_BLOCK_SIZE - rem)
        }
    }

    private fun skipExact(input: InputStream, bytes: Long) {
        var remaining = bytes
        val discard = ByteArray(4096)
        while (remaining > 0) {
            val r = input.read(discard, 0, minOf(discard.size.toLong(), remaining).toInt())
            if (r < 0) break
            remaining -= r
        }
    }

    private fun readNullTerminatedString(buf: ByteArray, offset: Int, maxLen: Int): String {
        var len = 0
        while (len < maxLen && buf[offset + len] != 0.toByte()) {
            len++
        }
        return String(buf, offset, len, StandardCharsets.UTF_8)
    }

    private fun parseTarSize(buf: ByteArray, offset: Int, length: Int): Long {
        // Handle GNU base-256 binary size if high bit of first byte is set
        if ((buf[offset].toInt() and 0x80) != 0) {
            var acc = 0L
            for (i in 1 until length) {
                acc = (acc shl 8) or (buf[offset + i].toLong() and 0xFFL)
            }
            return acc
        }
        return parseTarOctal(buf, offset, length)
    }

    private fun parseTarOctal(buf: ByteArray, offset: Int, length: Int): Long {
        val str = readNullTerminatedString(buf, offset, length).trim()
        if (str.isEmpty()) return 0L
        return str.toLongOrNull(8) ?: 0L
    }

    private fun parsePaxPath(paxContent: String): String? {
        var idx = 0
        while (idx < paxContent.length) {
            val spaceIdx = paxContent.indexOf(' ', idx)
            if (spaceIdx <= idx) break
            val newlineIdx = paxContent.indexOf('\n', spaceIdx + 1)
            val endIdx = if (newlineIdx >= 0) newlineIdx else paxContent.length
            val kv = paxContent.substring(spaceIdx + 1, endIdx)
            if (kv.startsWith("path=")) {
                return kv.removePrefix("path=")
            }
            idx = endIdx + 1
        }
        return null
    }

    internal fun findSingleYprXmlUnder(typeDir: Path): Path? {
        if (!typeDir.isDirectory()) return null
        return findAllYprXmlsUnder(typeDir).firstOrNull()
    }

    private fun findAllYprXmlsUnder(rootDir: Path): List<Path> {
        if (!rootDir.isDirectory()) return emptyList()
        val found = mutableListOf<Path>()
        Files.walkFileTree(rootDir, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (file.fileName?.toString() == "ypr.xml") {
                    found.add(file)
                }
                return FileVisitResult.CONTINUE
            }
        })
        return found
    }

    internal fun parseXml(xmlPath: Path): Document {
        val raw = Files.readString(xmlPath, StandardCharsets.UTF_8)
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        }
        return factory.newDocumentBuilder().parse(InputSource(StringReader(raw)))
    }

    private fun writeXml(doc: Document, targetPath: Path) {
        doc.xmlStandalone = true
        stripWhitespaceTextNodes(doc.documentElement)
        val transformer = TransformerFactory.newInstance().newTransformer().apply {
            setOutputProperty(OutputKeys.ENCODING, "UTF-8")
            setOutputProperty(OutputKeys.INDENT, "yes")
            setOutputProperty(OutputKeys.STANDALONE, "yes")
            setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "4")
        }
        val writer = StringWriter()
        transformer.transform(DOMSource(doc), StreamResult(writer))
        Files.writeString(targetPath, writer.toString(), StandardCharsets.UTF_8)
    }

    private fun stripWhitespaceTextNodes(node: Node?) {
        if (node == null) return
        val children = node.childNodes
        var i = children.length - 1
        while (i >= 0) {
            val child = children.item(i)
            if (child.nodeType == Node.TEXT_NODE && child.textContent.isNullOrBlank()) {
                node.removeChild(child)
            } else if (child.nodeType == Node.ELEMENT_NODE) {
                stripWhitespaceTextNodes(child)
            }
            i--
        }
    }

    internal fun childText(parent: Element?, tagName: String): String {
        if (parent == null) return ""
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node is Element && node.tagName == tagName) {
                return node.textContent?.trim().orEmpty()
            }
        }
        return ""
    }

    private fun setDirectChildText(parent: Element?, tagName: String, value: String) {
        if (parent == null) return
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node is Element && node.tagName == tagName) {
                node.textContent = value
                return
            }
        }
    }

    private fun setProductFormType(root: Element?, localizedType: String) {
        if (root == null) return
        val children = root.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node is Element && node.tagName == "productForm") {
                setDirectChildText(node, "type", localizedType)
                return
            }
        }
    }

    private fun appendTextElement(doc: Document, parent: Element, tagName: String, value: String) {
        val el = doc.createElement(tagName)
        el.textContent = value
        parent.appendChild(el)
    }

    private fun directorySizeBytes(dir: Path): Long {
        if (!dir.exists()) return 0L
        var sum = 0L
        runCatching {
            Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    sum += attrs.size()
                    return FileVisitResult.CONTINUE
                }
            })
        }
        return sum
    }

    private fun formatHumanSize(bytes: Long): String {
        if (bytes <= 0L) return "0"
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.2f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%.2f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    private fun deleteRecursivelyQuietly(path: Path) {
        if (!path.exists()) return
        runCatching {
            Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): FileVisitResult {
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }
}
