package com.tanner.bip.deps

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.tanner.base.BusinessException
import com.tanner.base.YonDevToolsPaths
import com.tanner.bip.config.BipCredentialStore
import com.tanner.bip.config.BipProjectSettings
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

object BipMavenSettingsService {

    const val RELATIVE_SETTINGS_PATH: String = "${YonDevToolsPaths.WORK_DIR_NAME}/maven/${YonDevToolsPaths.SETTINGS_XML_NAME}"
    const val SETTINGS_FILE_NAME: String = YonDevToolsPaths.SETTINGS_XML_NAME

    private val LOCAL_REPO_TAG_REGEX = Regex("<localRepository>\\s*([^<]+?)\\s*</localRepository>", RegexOption.DOT_MATCHES_ALL)
    private val REPO_URL_TAG_REGEX = Regex("<url>\\s*(https?://[^<]+?)\\s*</url>", RegexOption.IGNORE_CASE)
    private val HTTP_REPO_URL_TAG_REGEX = Regex("<url>\\s*http://(?!0\\.0\\.0\\.0)[^<]+?\\s*</url>", RegexOption.IGNORE_CASE)
    private const val HTTP_BLOCKER_MIRROR_ID: String = "maven-default-http-blocker"
    private const val YONYOU_PUBLIC_REPO_ID: String = "yonyou-public"
    private const val YONYOU_PUBLIC_REPO_URL: String = "https://repo.yyrd.com/artifactory/yonyou-public/"
    private const val YONYOU_REMOTE_CACHE_ID: String = "maven-yonyou-remote-cache"
    private const val YONYOU_REMOTE_CACHE_URL: String = "https://repo.yyrd.com/artifactory/maven-yonyou-remote-cache/"
    internal const val USER_DERIVED_SETTINGS_MARKER: String = "<!-- yon-devtools:derived-from-user-settings -->"
    private val LEGACY_SETTINGS_NS_REGEX = Regex("http://maven\\.apache\\.org/SETTINGS/1\\.[01]\\.0")

    data class PreparedManagedSettingsUpdate(
        val targetPath: Path,
        val originalContent: String,
        val updatedContent: String
    ) {
        val hasChanges: Boolean get() = updatedContent != originalContent
    }
    private val LEGACY_SETTINGS_XSD_REGEX = Regex("https?://maven\\.apache\\.org/xsd/settings-1\\.[01]\\.0\\.xsd")

    data class SanitizedRootSettings(
        val effectiveSettingsPath: Path,
        val strippedForeignLocalRepo: String?,
        val injectedHttpUnblockMirror: Boolean = false,
        val injectedYonyouPublicFallback: Boolean = false,
        val upgradedSchemaTo120: Boolean = false
    )

    @JvmStatic
    fun resolveProjectSettingsXmlPath(project: Project): Path {
        BipIdeaMavenBridge.getProjectUserSettingsFile(project)
            ?.takeIf { it.isRegularFile() }
            ?.let { return it }

        val basePath = project.basePath ?: "."
        val root = Paths.get(basePath)
        val managedSettings = YonDevToolsPaths.projectMavenSettingsPath(root)
        val rootSettings = root.resolve(SETTINGS_FILE_NAME)
        val legacyYoncodeSettings = YonDevToolsPaths.legacyYoncodeSettingsPath(root)
        return when {
            managedSettings.isRegularFile() -> managedSettings
            rootSettings.isRegularFile() -> rootSettings
            legacyYoncodeSettings.isRegularFile() -> legacyYoncodeSettings
            else -> managedSettings
        }
    }

    @JvmStatic
    fun discoverRootPomFiles(workspaceRoot: Path, maxDepth: Int = 4): List<Path> {
        if (!workspaceRoot.exists() || !workspaceRoot.isDirectory()) {
            return emptyList()
        }
        val rootPom = workspaceRoot.resolve("pom.xml")
        if (rootPom.isRegularFile()) {
            return listOf(rootPom)
        }
        val found = mutableListOf<Path>()
        Files.walkFileTree(
            workspaceRoot,
            emptySet(),
            maxDepth,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (dir != workspaceRoot) {
                        val name = dir.fileName?.toString().orEmpty()
                        if (name.startsWith(".") || name in YonDevToolsPaths.IGNORED_WORKSPACE_DIRS) {
                            return FileVisitResult.SKIP_SUBTREE
                        }
                        val pom = dir.resolve("pom.xml")
                        if (pom.isRegularFile()) {
                            found.add(pom)
                            return FileVisitResult.SKIP_SUBTREE
                        }
                    }
                    return FileVisitResult.CONTINUE
                }
            }
        )
        return found.sortedBy { it.toString() }
    }

    @JvmStatic
    @JvmOverloads
    fun ensureAndBindProjectMavenSettings(
        project: Project,
        overwriteExisting: Boolean = false
    ): Path {
        val basePath = project.basePath ?: throw IllegalStateException("未找到项目根目录")
        val root = Paths.get(basePath)
        val rootSettings = root.resolve(SETTINGS_FILE_NAME)
        val managedSettings = YonDevToolsPaths.projectMavenSettingsPath(root)
        val legacyYoncodeSettings = YonDevToolsPaths.legacyYoncodeSettingsPath(root)

        val normRoot = root.toAbsolutePath().normalize()
        val normRootSettings = rootSettings.toAbsolutePath().normalize()
        val normManagedSettings = managedSettings.toAbsolutePath().normalize()
        val normLegacyYoncode = legacyYoncodeSettings.toAbsolutePath().normalize()

        val chosenPath = if (!overwriteExisting) {
            val currentlyBound = BipIdeaMavenBridge.getProjectUserSettingsFile(project)
                ?.toAbsolutePath()?.normalize()
                ?.takeIf { it.isRegularFile() }
            when {
                currentlyBound != null && currentlyBound.startsWith(normRoot) -> {
                    when (currentlyBound) {
                        normManagedSettings -> ensureManagedSettingsXml(project, overwrite = false)
                        normLegacyYoncode -> {
                            val migrated = migrateLegacySettingsXml(root, normLegacyYoncode, normManagedSettings)
                            val creds = BipCredentialStore.getMavenRepoCredentials(project)
                            syncCredentialsInManagedSettingsXml(migrated, creds?.first, creds?.second)
                            migrated
                        }
                        normRootSettings -> prepareUsableRootSettingsXml(normRootSettings, normManagedSettings).effectiveSettingsPath
                        else -> {
                            // User-maintained project settings (e.g. config/team-settings.xml) MUST NEVER be modified in-place;
                            // if repository/HTTP/schema upgrades are needed, emit a sanitized copy into .yon-devtools/maven/settings.xml.
                            prepareUsableRootSettingsXml(currentlyBound, normManagedSettings).effectiveSettingsPath
                        }
                    }
                }
                normManagedSettings.isRegularFile() -> ensureManagedSettingsXml(project, overwrite = false)
                normRootSettings.isRegularFile() ->
                    prepareUsableRootSettingsXml(normRootSettings, normManagedSettings).effectiveSettingsPath
                normLegacyYoncode.isRegularFile() -> {
                    val migrated = migrateLegacySettingsXml(root, normLegacyYoncode, normManagedSettings)
                    val creds = BipCredentialStore.getMavenRepoCredentials(project)
                    syncCredentialsInManagedSettingsXml(migrated, creds?.first, creds?.second)
                    migrated
                }
                else -> ensureManagedSettingsXml(project, overwrite = false)
            }
        } else {
            ensureManagedSettingsXml(project, overwrite = true)
        }

        BipIdeaMavenBridge.bindProjectSettingsAndSync(project, chosenPath, downloadSources = true)
        return chosenPath
    }

    private fun migrateLegacySettingsXml(
        workspaceRoot: Path,
        legacySettings: Path,
        managedSettings: Path
    ): Path {
        YonDevToolsPaths.ensureProjectMavenSettingsParent(workspaceRoot)
        if (!managedSettings.isRegularFile() && legacySettings.isRegularFile()) {
            val raw = Files.readString(legacySettings, StandardCharsets.UTF_8)
            writeSettingsAtomically(managedSettings, raw)
        }
        upgradeExistingSettingsInPlace(managedSettings)
        return managedSettings
    }

    @JvmStatic
    fun resolveRecommendedMavenRepoDomain(project: Project): String {
        val bipSettings = BipProjectSettings.getInstance(project)
        val fromSettings = bipSettings.effectiveMavenRepoDomain(project)
        if (fromSettings != BipProjectSettings.DEFAULT_MAVEN_REPO_DOMAIN ||
            bipSettings.state.mavenRepoDomain.isNotBlank()
        ) {
            return normalizeRepoDomain(fromSettings)
        }
        val basePath = project.basePath
        if (!basePath.isNullOrBlank()) {
            val root = Paths.get(basePath)
            val candidates = listOf(
                root.resolve(SETTINGS_FILE_NAME),
                YonDevToolsPaths.legacyYoncodeSettingsPath(root)
            )
            for (candidate in candidates) {
                if (candidate.isRegularFile()) {
                    val extracted = extractRepoDomainFromSettingsXml(
                        runCatching { Files.readString(candidate, StandardCharsets.UTF_8) }.getOrNull()
                    )
                    if (!extracted.isNullOrBlank()) {
                        return normalizeRepoDomain(extracted)
                    }
                }
            }
        }
        return normalizeRepoDomain(fromSettings)
    }

    @JvmStatic
    fun extractRepoDomainFromSettingsXml(xmlContent: String?): String? {
        if (xmlContent.isNullOrBlank()) return null
        val match = REPO_URL_TAG_REGEX.find(xmlContent) ?: return null
        val rawUrl = match.groupValues[1].trim()
        return normalizeRepoDomain(rawUrl)
    }

    /**
     * Checks whether `rootSettings` contains a hardcoded `<localRepository>` from another colleague's machine,
     * OR declares plain `http://` repositories without overriding Maven 3.8.1+/3.9+'s `maven-default-http-blocker`.
     * Clones a sanitized copy into `.yon-devtools/maven/settings.xml` so git-tracked `settings.xml` remains untouched.
     */
    @JvmStatic
    fun prepareUsableRootSettingsXml(
        rootSettings: Path,
        managedFallbackTarget: Path
    ): SanitizedRootSettings {
        val rawXml = Files.readString(rootSettings, StandardCharsets.UTF_8)
        val localRepoMatch = LOCAL_REPO_TAG_REGEX.find(rawXml)
        val declaredRepo = localRepoMatch?.groupValues?.get(1)?.trim()
        val invalidLocalRepo = declaredRepo != null && !isLocalRepositoryPathUsable(declaredRepo)
        val needsHttpUnblock = requiresHttpBlockerOverride(rawXml)
        val needsYonyouPublicFallback = requiresYonyouPublicFallback(rawXml)
        val needsExistingSchemaFix = requiresSchema120Upgrade(rawXml)

        if (!invalidLocalRepo && !needsHttpUnblock && !needsYonyouPublicFallback && !needsExistingSchemaFix) {
            return SanitizedRootSettings(rootSettings, null)
        }

        var sanitizedXml = if (invalidLocalRepo) rawXml.replace(LOCAL_REPO_TAG_REGEX, "") else rawXml
        if (needsYonyouPublicFallback) {
            sanitizedXml = injectYonyouPublicFallbackRepos(sanitizedXml)
        }
        if (needsHttpUnblock) {
            sanitizedXml = injectHttpBlockerMirrorOverride(sanitizedXml)
        }
        if (requiresSchema120Upgrade(sanitizedXml)) {
            sanitizedXml = upgradeSettingsSchemaTo120(sanitizedXml)
        }
        if (!sanitizedXml.contains(USER_DERIVED_SETTINGS_MARKER)) {
            sanitizedXml = injectUserDerivedMarker(sanitizedXml)
        }
        val upgradedSchema = sanitizedXml.contains("SETTINGS/1.2.0") && !rawXml.contains("SETTINGS/1.2.0")
        ensureWorkDirGitignoreIfInsideWorkDir(managedFallbackTarget)
        writeSettingsAtomically(managedFallbackTarget, sanitizedXml)
        refreshSettingsInVfs(managedFallbackTarget)
        return SanitizedRootSettings(
            effectiveSettingsPath = managedFallbackTarget,
            strippedForeignLocalRepo = if (invalidLocalRepo) declaredRepo else null,
            injectedHttpUnblockMirror = needsHttpUnblock,
            injectedYonyouPublicFallback = needsYonyouPublicFallback,
            upgradedSchemaTo120 = upgradedSchema
        )
    }

    private fun ensureWorkDirGitignoreIfInsideWorkDir(targetFile: Path) {
        var cur: Path? = targetFile.parent
        while (cur != null) {
            if (cur.fileName?.toString() == YonDevToolsPaths.WORK_DIR_NAME) {
                cur.parent?.let { YonDevToolsPaths.ensureProjectWorkDir(it) }
                break
            }
            cur = cur.parent
        }
    }

    internal fun requiresYonyouPublicFallback(xmlContent: String): Boolean {
        return !xmlContent.contains(YONYOU_PUBLIC_REPO_URL)
    }

    internal fun injectYonyouPublicFallbackRepos(xmlContent: String): String {
        if (!requiresYonyouPublicFallback(xmlContent)) {
            return xmlContent
        }
        val extraRepos = """
                <repository>
                    <id>$YONYOU_PUBLIC_REPO_ID</id>
                    <name>$YONYOU_PUBLIC_REPO_ID</name>
                    <url>$YONYOU_PUBLIC_REPO_URL</url>
                    <releases>
                        <enabled>true</enabled>
                        <checksumPolicy>ignore</checksumPolicy>
                    </releases>
                    <snapshots>
                        <enabled>true</enabled>
                        <checksumPolicy>ignore</checksumPolicy>
                    </snapshots>
                </repository>
                <repository>
                    <id>$YONYOU_REMOTE_CACHE_ID</id>
                    <name>$YONYOU_REMOTE_CACHE_ID</name>
                    <url>$YONYOU_REMOTE_CACHE_URL</url>
                    <releases>
                        <enabled>true</enabled>
                        <checksumPolicy>ignore</checksumPolicy>
                    </releases>
                    <snapshots>
                        <enabled>true</enabled>
                        <checksumPolicy>ignore</checksumPolicy>
                    </snapshots>
                </repository>
        """.trimIndent().prependIndent("                ")

        val extraPluginRepo = """
                <pluginRepository>
                    <id>$YONYOU_PUBLIC_REPO_ID</id>
                    <name>$YONYOU_PUBLIC_REPO_ID</name>
                    <url>$YONYOU_PUBLIC_REPO_URL</url>
                    <releases>
                        <enabled>true</enabled>
                        <checksumPolicy>ignore</checksumPolicy>
                    </releases>
                    <snapshots>
                        <enabled>true</enabled>
                        <checksumPolicy>ignore</checksumPolicy>
                    </snapshots>
                </pluginRepository>
        """.trimIndent().prependIndent("                ")

        var updated = xmlContent
        if (updated.contains("</repositories>")) {
            updated = updated.replaceFirst("</repositories>", "$extraRepos\n            </repositories>")
        }
        if (updated.contains("</pluginRepositories>")) {
            updated = updated.replaceFirst("</pluginRepositories>", "$extraPluginRepo\n            </pluginRepositories>")
        }
        return updated
    }

    internal fun requiresHttpBlockerOverride(xmlContent: String): Boolean {
        return HTTP_REPO_URL_TAG_REGEX.containsMatchIn(xmlContent) &&
            !xmlContent.contains(HTTP_BLOCKER_MIRROR_ID)
    }

    internal fun injectHttpBlockerMirrorOverride(xmlContent: String): String {
        if (!requiresHttpBlockerOverride(xmlContent)) {
            return xmlContent
        }
        val mirrorEntry = """
        <!-- Maven 3.8.1+ (SETTINGS 1.2.0): 允许访问私有云 HTTP 私服，避免 maven-default-http-blocker 拦截 -->
        <mirror>
            <id>$HTTP_BLOCKER_MIRROR_ID</id>
            <mirrorOf>external:dont-block-http</mirrorOf>
            <name>Allow HTTP private cloud repositories</name>
            <url>http://0.0.0.0/</url>
            <blocked>false</blocked>
        </mirror>
        """.trimIndent().prependIndent("        ")

        val withMirror = if (xmlContent.contains("</mirrors>")) {
            xmlContent.replaceFirst("</mirrors>", "$mirrorEntry\n    </mirrors>")
        } else if (xmlContent.contains("</settings>")) {
            val block = "    <mirrors>\n$mirrorEntry\n    </mirrors>\n</settings>"
            xmlContent.replaceFirst("</settings>", block)
        } else {
            xmlContent
        }
        return upgradeSettingsSchemaTo120(withMirror)
    }

    internal fun requiresSchema120Upgrade(xmlContent: String): Boolean {
        return xmlContent.contains("<blocked>") &&
            (LEGACY_SETTINGS_NS_REGEX.containsMatchIn(xmlContent) ||
                LEGACY_SETTINGS_XSD_REGEX.containsMatchIn(xmlContent))
    }

    internal fun upgradeSettingsSchemaTo120(xmlContent: String): String {
        if (!xmlContent.contains("<blocked>")) {
            return xmlContent
        }
        return xmlContent
            .replace(LEGACY_SETTINGS_NS_REGEX, "http://maven.apache.org/SETTINGS/1.2.0")
            .replace(LEGACY_SETTINGS_XSD_REGEX, "https://maven.apache.org/xsd/settings-1.2.0.xsd")
    }

    internal fun upgradeExistingSettingsInPlace(settingsFile: Path): Boolean {
        if (!settingsFile.isRegularFile()) return false
        val raw = runCatching { Files.readString(settingsFile, StandardCharsets.UTF_8) }.getOrNull() ?: return false
        var updated = raw
        if (requiresYonyouPublicFallback(updated)) {
            updated = injectYonyouPublicFallbackRepos(updated)
        }
        if (requiresHttpBlockerOverride(updated)) {
            updated = injectHttpBlockerMirrorOverride(updated)
        }
        if (requiresSchema120Upgrade(updated)) {
            updated = upgradeSettingsSchemaTo120(updated)
        }
        if (updated != raw) {
            writeSettingsAtomically(settingsFile, updated)
            refreshSettingsInVfs(settingsFile)
            return true
        }
        return false
    }

    private fun refreshSettingsInVfs(file: Path) {
        runCatching {
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)?.refresh(false, false)
        }
    }

    @JvmStatic
    fun isLocalRepositoryPathUsable(rawPath: String): Boolean {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return true
        if (!SystemInfo.isWindows && Regex("^[a-zA-Z]:[\\\\/]").containsMatchIn(trimmed)) {
            return false
        }
        val expanded = if (trimmed.startsWith("~/")) {
            System.getProperty("user.home").orEmpty() + trimmed.removePrefix("~")
        } else {
            trimmed.replace("\${user.home}", System.getProperty("user.home").orEmpty())
        }
        return try {
            val path = Paths.get(expanded).toAbsolutePath().normalize()
            if (Files.isDirectory(path)) {
                return Files.isWritable(path)
            }
            var ancestor: Path? = path.parent
            while (ancestor != null && !Files.exists(ancestor)) {
                ancestor = ancestor.parent
            }
            ancestor != null && Files.isDirectory(ancestor) && Files.isWritable(ancestor)
        } catch (_: Exception) {
            false
        }
    }

    @JvmStatic
    fun purgeYonyouLastUpdatedCache(localMavenRepo: Path): Int {
        var deleted = 0
        for (sub in listOf("com/yonyou", "cn/yonyou")) {
            val root = localMavenRepo.resolve(sub)
            if (!root.isDirectory()) continue
            runCatching {
                Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        val name = file.fileName?.toString().orEmpty()
                        if (name.endsWith(".lastUpdated") ||
                            name == "resolver-status.properties" ||
                            name == "_remote.repositories"
                        ) {
                            if (Files.deleteIfExists(file)) {
                                deleted++
                            }
                        }
                        return FileVisitResult.CONTINUE
                    }
                })
            }
        }
        return deleted
    }

    @JvmStatic
    fun ensureManagedSettingsXml(project: Project, overwrite: Boolean): Path {
        val basePath = project.basePath ?: throw IllegalStateException("未找到项目根目录")
        val root = Paths.get(basePath)
        val targetPath = YonDevToolsPaths.ensureProjectMavenSettingsParent(root)
        if (overwrite || !targetPath.exists()) {
            val legacyPath = YonDevToolsPaths.legacyYoncodeSettingsPath(root)
            if (!overwrite && legacyPath.isRegularFile()) {
                val migrated = migrateLegacySettingsXml(root, legacyPath, targetPath)
                val creds = BipCredentialStore.getMavenRepoCredentials(project)
                syncCredentialsInManagedSettingsXml(migrated, creds?.first, creds?.second)
                return migrated
            }
            val effectiveDomain = resolveRecommendedMavenRepoDomain(project)
            val creds = BipCredentialStore.getMavenRepoCredentials(project)
            val xml = renderSettingsXml(
                repoDomain = effectiveDomain,
                username = creds?.first,
                password = creds?.second
            )
            writeSettingsAtomically(targetPath, xml)
            refreshSettingsInVfs(targetPath)
        } else {
            upgradeExistingSettingsInPlace(targetPath)
            val effectiveDomain = resolveRecommendedMavenRepoDomain(project)
            val creds = BipCredentialStore.getMavenRepoCredentials(project)
            syncManagedSettingsXml(targetPath, effectiveDomain, creds?.first, creds?.second)
        }
        return targetPath
    }

    private fun injectUserDerivedMarker(xmlContent: String): String {
        val declEnd = xmlContent.indexOf("?>")
        return if (xmlContent.trimStart().startsWith("<?xml") && declEnd >= 0) {
            xmlContent.substring(0, declEnd + 2) + "\n$USER_DERIVED_SETTINGS_MARKER" + xmlContent.substring(declEnd + 2)
        } else {
            "$USER_DERIVED_SETTINGS_MARKER\n$xmlContent"
        }
    }

    /**
     * Pre-parses, validates ownership, and pre-renders updates to `.yon-devtools/maven/settings.xml`
     * (both `jfrog` repository/pluginRepository URLs and `jfrog` server credentials) WITHOUT mutating disk,
     * so callers can validate everything before committing project state or credentials.
     */
    @JvmStatic
    @Throws(BusinessException::class)
    fun prepareManagedSettingsUpdate(
        project: Project,
        targetRepoDomain: String?,
        username: String?,
        password: String?
    ): PreparedManagedSettingsUpdate? {
        val basePath = project.basePath?.takeIf { it.isNotBlank() } ?: return null
        val managedPath = YonDevToolsPaths.projectMavenSettingsPath(Paths.get(basePath))
        if (!managedPath.isRegularFile()) return null
        val raw = try {
            Files.readString(managedPath, StandardCharsets.UTF_8)
        } catch (e: Exception) {
            throw BusinessException("读取托管 Maven settings.xml 失败: ${e.message}", e)
        }
        val updated = updateManagedSettingsRepositoryAndCredentialsInXml(
            xmlContent = raw,
            targetRepoDomain = targetRepoDomain,
            username = username,
            password = password
        )
        return PreparedManagedSettingsUpdate(
            targetPath = managedPath,
            originalContent = raw,
            updatedContent = updated
        )
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun commitPreparedManagedSettingsUpdate(prepared: PreparedManagedSettingsUpdate?): Boolean {
        if (prepared == null || !prepared.hasChanges) return false
        try {
            writeSettingsAtomically(prepared.targetPath, prepared.updatedContent)
            refreshSettingsInVfs(prepared.targetPath)
            return true
        } catch (e: Exception) {
            throw BusinessException("写入托管 Maven settings.xml 失败: ${e.message}", e)
        }
    }

    @JvmStatic
    fun rollbackManagedSettingsUpdate(prepared: PreparedManagedSettingsUpdate?) {
        if (prepared == null || !prepared.hasChanges) return
        runCatching {
            writeSettingsAtomically(prepared.targetPath, prepared.originalContent)
            refreshSettingsInVfs(prepared.targetPath)
        }
    }

    /**
     * Synchronizes both the plugin-managed `jfrog` repository/pluginRepository URLs and
     * `<server><id>jfrog</id>...</server>` credentials inside `.yon-devtools/maven/settings.xml`.
     */
    @JvmStatic
    @Throws(BusinessException::class)
    fun syncExistingManagedSettingsCredentials(project: Project): Boolean {
        val effectiveDomain = resolveRecommendedMavenRepoDomain(project)
        val creds = BipCredentialStore.getMavenRepoCredentials(project)
        val prepared = prepareManagedSettingsUpdate(project, effectiveDomain, creds?.first, creds?.second)
            ?: return false
        return commitPreparedManagedSettingsUpdate(prepared)
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun syncManagedSettingsXml(
        managedSettingsFile: Path,
        targetRepoDomain: String?,
        username: String?,
        password: String?
    ): Boolean {
        if (!managedSettingsFile.isRegularFile()) return false
        val raw = try {
            Files.readString(managedSettingsFile, StandardCharsets.UTF_8)
        } catch (e: Exception) {
            throw BusinessException("读取托管 Maven settings.xml 失败: ${e.message}", e)
        }
        val updated = updateManagedSettingsRepositoryAndCredentialsInXml(raw, targetRepoDomain, username, password)
        if (updated == raw) return false
        writeSettingsAtomically(managedSettingsFile, updated)
        refreshSettingsInVfs(managedSettingsFile)
        return true
    }

    @JvmStatic
    fun syncCredentialsInManagedSettingsXml(
        managedSettingsFile: Path,
        username: String?,
        password: String?
    ): Boolean {
        if (!managedSettingsFile.isRegularFile()) return false
        val raw = runCatching { Files.readString(managedSettingsFile, StandardCharsets.UTF_8) }.getOrNull()
            ?: return false
        val updated = updateJfrogServerCredentialsInXml(raw, username, password)
        if (updated == raw) return false
        writeSettingsAtomically(managedSettingsFile, updated)
        refreshSettingsInVfs(managedSettingsFile)
        return true
    }

    @JvmStatic
    @Throws(BusinessException::class)
    internal fun updateJfrogServerCredentialsInXml(
        xmlContent: String,
        username: String?,
        password: String?
    ): String {
        return updateManagedSettingsRepositoryAndCredentialsInXml(
            xmlContent = xmlContent,
            targetRepoDomain = null,
            username = username,
            password = password
        )
    }

    @JvmStatic
    @Throws(BusinessException::class)
    internal fun updateManagedSettingsRepositoryAndCredentialsInXml(
        xmlContent: String,
        targetRepoDomain: String?,
        username: String?,
        password: String?
    ): String {
        val cleanUser = username?.trim().orEmpty()
        val cleanPass = password.orEmpty()
        val normalizedTargetDomain = targetRepoDomain?.trim()?.takeIf { it.isNotEmpty() }?.let { normalizeRepoDomain(it) }
        val isUserDerived = xmlContent.contains(USER_DERIVED_SETTINGS_MARKER)

        val doc = parseMavenSettingsXml(xmlContent)
        val root = doc.documentElement
            ?: throw BusinessException("托管 Maven settings.xml 缺少根节点，已保留原文件")
        if (localElementName(root) != "settings") {
            throw BusinessException("托管 Maven settings.xml 根节点不是 <settings>，已保留原文件")
        }

        var mutated = false
        var updatedRepoUrls = false

        if (normalizedTargetDomain != null) {
            val expectedRepoUrl = "$normalizedTargetDomain/artifactory/repository/"
            val expectedPluginRepoUrl = "$normalizedTargetDomain/artifactory/repository"
            val jfrogRepos = ArrayList<Pair<Element, Boolean>>()
            for (profilesElem in directChildElements(root, "profiles")) {
                for (profileElem in directChildElements(profilesElem, "profile")) {
                    for (reposElem in directChildElements(profileElem, "repositories")) {
                        for (repoElem in directChildElements(reposElem, "repository")) {
                            val idElem = directChildElements(repoElem, "id").firstOrNull() ?: continue
                            if (idElem.textContent.trim() == "jfrog") {
                                jfrogRepos.add(repoElem to false)
                            }
                        }
                    }
                    for (pluginReposElem in directChildElements(profileElem, "pluginRepositories")) {
                        for (pluginRepoElem in directChildElements(pluginReposElem, "pluginRepository")) {
                            val idElem = directChildElements(pluginRepoElem, "id").firstOrNull() ?: continue
                            if (idElem.textContent.trim() == "jfrog") {
                                jfrogRepos.add(pluginRepoElem to true)
                            }
                        }
                    }
                }
            }

            if (jfrogRepos.isNotEmpty()) {
                val existingUrls = jfrogRepos.mapNotNull { (elem, _) ->
                    directChildElements(elem, "url").firstOrNull()?.textContent?.trim()?.takeIf { it.isNotEmpty() }
                }
                val allMatchTarget = existingUrls.isNotEmpty() && existingUrls.all { url ->
                    normalizeRepoDomain(url).equals(normalizedTargetDomain, ignoreCase = true)
                }
                val allManagedArtifactoryUrls = existingUrls.isNotEmpty() && existingUrls.all { url ->
                    url.trimEnd('/').endsWith("/artifactory/repository", ignoreCase = true)
                }

                if (!allMatchTarget) {
                    if (isUserDerived || !allManagedArtifactoryUrls) {
                        throw BusinessException(
                            "当前托管 Maven settings.xml 派生自用户配置或包含自定义 jfrog 仓库地址，无法确认仓库归属，已停止自动写入凭据。" +
                                "请通过「重新生成 Maven settings.xml」重新绑定后再应用。"
                        )
                    }
                    for ((repoElem, isPluginRepo) in jfrogRepos) {
                        val urlElem = directChildElements(repoElem, "url").firstOrNull() ?: continue
                        val targetUrl = if (isPluginRepo) expectedPluginRepoUrl else expectedRepoUrl
                        if (urlElem.textContent.trim() != targetUrl) {
                            urlElem.textContent = targetUrl
                            mutated = true
                            updatedRepoUrls = true
                        }
                    }
                }
            } else if (isUserDerived && (cleanUser.isNotEmpty() || cleanPass.isNotEmpty())) {
                val hasJfrogServer = directChildElements(root, "servers").any { serversElem ->
                    directChildElements(serversElem, "server").any { serverElem ->
                        directChildElements(serverElem, "id").firstOrNull()?.textContent?.trim() == "jfrog"
                    }
                }
                if (hasJfrogServer) {
                    throw BusinessException(
                        "当前托管 Maven settings.xml 派生自用户配置且未找到托管 jfrog 仓库声明，无法确认凭据归属，已停止自动写入。" +
                            "请重新绑定或重新生成托管 Maven settings.xml。"
                    )
                }
            }
        }

        var matchedServers = 0
        for (serversElem in directChildElements(root, "servers")) {
            for (serverElem in directChildElements(serversElem, "server")) {
                val idElem = directChildElements(serverElem, "id").firstOrNull() ?: continue
                if (idElem.textContent.trim() != "jfrog") {
                    continue
                }
                matchedServers++
                val existingUsers = directChildElements(serverElem, "username")
                val existingPasses = directChildElements(serverElem, "password")
                val currentUserMatches = if (cleanUser.isEmpty()) {
                    existingUsers.isEmpty()
                } else {
                    existingUsers.size == 1 && existingUsers[0].textContent == cleanUser
                }
                val currentPassMatches = if (cleanPass.isEmpty()) {
                    existingPasses.isEmpty()
                } else {
                    existingPasses.size == 1 && existingPasses[0].textContent == cleanPass
                }
                if (currentUserMatches && currentPassMatches) {
                    continue
                }

                // Remove every direct <username> / <password> element (and trailing whitespace-only text sibling)
                for (elem in existingUsers + existingPasses) {
                    removeElementWithAdjacentIndent(serverElem, elem)
                }

                val nsUri = serverElem.namespaceURI
                val indent = detectChildIndent(serverElem, idElem)
                var insertAfter: Node = idElem
                if (cleanUser.isNotEmpty()) {
                    val userElem = createChildElement(doc, nsUri, "username", cleanUser)
                    insertAfter = insertElementAfterWithIndent(doc, serverElem, insertAfter, userElem, indent)
                }
                if (cleanPass.isNotEmpty()) {
                    val passElem = createChildElement(doc, nsUri, "password", cleanPass)
                    insertElementAfterWithIndent(doc, serverElem, insertAfter, passElem, indent)
                }
                mutated = true
            }
        }
        if (!mutated) {
            return xmlContent
        }

        var serialized = serializeMavenSettingsXml(doc, includeXmlDeclaration = xmlContent.trimStart().startsWith("<?xml"))
        if (updatedRepoUrls && normalizedTargetDomain != null && normalizedTargetDomain.startsWith("http://", ignoreCase = true)) {
            if (requiresHttpBlockerOverride(serialized)) {
                serialized = injectHttpBlockerMirrorOverride(serialized)
            }
            if (requiresSchema120Upgrade(serialized)) {
                serialized = upgradeSettingsSchemaTo120(serialized)
            }
        }
        if (matchedServers > 0) {
            verifyUpdatedJfrogCredentials(serialized, cleanUser, cleanPass)
        }
        if (updatedRepoUrls && normalizedTargetDomain != null) {
            verifyUpdatedJfrogRepoUrls(serialized, normalizedTargetDomain)
        }
        return serialized
    }

    @Throws(BusinessException::class)
    private fun verifyUpdatedJfrogRepoUrls(xmlContent: String, expectedNormalizedDomain: String) {
        val reparsed = parseMavenSettingsXml(xmlContent)
        val root = reparsed.documentElement ?: throw BusinessException("校验更新后的 Maven settings.xml 失败：缺少根节点")
        val expectedRepoUrl = "$expectedNormalizedDomain/artifactory/repository/"
        val expectedPluginRepoUrl = "$expectedNormalizedDomain/artifactory/repository"
        for (profilesElem in directChildElements(root, "profiles")) {
            for (profileElem in directChildElements(profilesElem, "profile")) {
                for (reposElem in directChildElements(profileElem, "repositories")) {
                    for (repoElem in directChildElements(reposElem, "repository")) {
                        if (directChildElements(repoElem, "id").firstOrNull()?.textContent?.trim() != "jfrog") continue
                        val actual = directChildElements(repoElem, "url").firstOrNull()?.textContent?.trim().orEmpty()
                        if (actual != expectedRepoUrl) {
                            throw BusinessException("校验更新后的 Maven settings.xml 失败：jfrog 仓库地址未更新为 $expectedRepoUrl")
                        }
                    }
                }
                for (pluginReposElem in directChildElements(profileElem, "pluginRepositories")) {
                    for (pluginRepoElem in directChildElements(pluginReposElem, "pluginRepository")) {
                        if (directChildElements(pluginRepoElem, "id").firstOrNull()?.textContent?.trim() != "jfrog") continue
                        val actual = directChildElements(pluginRepoElem, "url").firstOrNull()?.textContent?.trim().orEmpty()
                        if (actual != expectedPluginRepoUrl) {
                            throw BusinessException("校验更新后的 Maven settings.xml 失败：jfrog 插件仓库地址未更新为 $expectedPluginRepoUrl")
                        }
                    }
                }
            }
        }
    }

    @Throws(BusinessException::class)
    private fun parseMavenSettingsXml(xmlContent: String): Document {
        return try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                isIgnoringComments = false
                isExpandEntityReferences = false
                setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            }
            factory.newDocumentBuilder().parse(InputSource(StringReader(xmlContent)))
        } catch (e: Exception) {
            throw BusinessException("解析托管 Maven settings.xml 失败，已保留原文件: ${e.message}", e)
        }
    }

    private fun localElementName(elem: Element): String =
        elem.localName ?: elem.tagName.substringAfter(':')

    private fun directChildElements(parent: Element, expectedLocalName: String): List<Element> {
        val result = ArrayList<Element>()
        var node: Node? = parent.firstChild
        while (node != null) {
            if (node.nodeType == Node.ELEMENT_NODE) {
                val elem = node as Element
                if (localElementName(elem) == expectedLocalName) {
                    result.add(elem)
                }
            }
            node = node.nextSibling
        }
        return result
    }

    private fun removeElementWithAdjacentIndent(parent: Element, elem: Element) {
        val prev = elem.previousSibling
        if (prev != null && prev.nodeType == Node.TEXT_NODE) {
            val text = prev.textContent.orEmpty()
            if (text.isBlank() && text.contains('\n')) {
                parent.removeChild(prev)
            }
        }
        parent.removeChild(elem)
    }

    private fun detectChildIndent(parent: Element, referenceElem: Element): String? {
        val prev = referenceElem.previousSibling
        if (prev != null && prev.nodeType == Node.TEXT_NODE) {
            val text = prev.textContent.orEmpty()
            val nl = text.lastIndexOf('\n')
            if (nl >= 0) {
                return text.substring(nl)
            }
        }
        return null
    }

    private fun createChildElement(doc: Document, nsUri: String?, name: String, value: String): Element {
        val elem = if (nsUri.isNullOrBlank()) {
            doc.createElement(name)
        } else {
            doc.createElementNS(nsUri, name)
        }
        elem.textContent = value
        return elem
    }

    private fun insertElementAfterWithIndent(
        doc: Document,
        parent: Element,
        anchor: Node,
        newElem: Element,
        indent: String?
    ): Element {
        val next = anchor.nextSibling
        if (indent != null) {
            parent.insertBefore(doc.createTextNode(indent), next)
        }
        parent.insertBefore(newElem, next)
        return newElem
    }

    private fun serializeMavenSettingsXml(doc: Document, includeXmlDeclaration: Boolean): String {
        val tf = TransformerFactory.newInstance()
        runCatching { tf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        val transformer = tf.newTransformer()
        transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, if (includeXmlDeclaration) "no" else "yes")
        transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8")
        val writer = StringWriter()
        transformer.transform(DOMSource(doc), StreamResult(writer))
        return writer.toString()
    }

    @Throws(BusinessException::class)
    private fun verifyUpdatedJfrogCredentials(xmlContent: String, expectedUser: String, expectedPass: String) {
        val reparsed = parseMavenSettingsXml(xmlContent)
        val root = reparsed.documentElement ?: throw BusinessException("校验更新后的 Maven settings.xml 失败：缺少根节点")
        for (serversElem in directChildElements(root, "servers")) {
            for (serverElem in directChildElements(serversElem, "server")) {
                val idElem = directChildElements(serverElem, "id").firstOrNull() ?: continue
                if (idElem.textContent.trim() != "jfrog") continue
                val users = directChildElements(serverElem, "username")
                val passes = directChildElements(serverElem, "password")
                val userOk = if (expectedUser.isEmpty()) users.isEmpty() else users.size == 1 && users[0].textContent == expectedUser
                val passOk = if (expectedPass.isEmpty()) passes.isEmpty() else passes.size == 1 && passes[0].textContent == expectedPass
                if (!userOk || !passOk) {
                    throw BusinessException("校验更新后的 Maven settings.xml 失败：jfrog 服务器凭据节点未达预期状态")
                }
            }
        }
    }

    private val OWNER_ONLY_FILE_PERMS: Set<PosixFilePermission> =
        PosixFilePermissions.fromString("rw-------")

    private fun writeSettingsAtomically(targetPath: Path, content: String) {
        val normTarget = targetPath.toAbsolutePath().normalize()
        val parent = normTarget.parent ?: throw IllegalStateException("无效 Maven settings 路径: $targetPath")
        Files.createDirectories(parent)

        val supportsPosix = runCatching {
            Files.getFileStore(parent).supportsFileAttributeView("posix")
        }.getOrDefault(false)
        val existingPerms = if (supportsPosix && Files.isRegularFile(normTarget)) {
            runCatching { Files.getPosixFilePermissions(normTarget) }.getOrNull()
        } else {
            null
        }
        // Always enforce at most 0600 on managed settings files (never widen existing 0600 to 0644)
        val desiredPerms = if (existingPerms != null) {
            val intersected = existingPerms.intersect(OWNER_ONLY_FILE_PERMS)
            if (PosixFilePermission.OWNER_READ in intersected && PosixFilePermission.OWNER_WRITE in intersected) {
                intersected
            } else {
                OWNER_ONLY_FILE_PERMS
            }
        } else {
            OWNER_ONLY_FILE_PERMS
        }

        val tmp = parent.resolve(".${normTarget.fileName}.${java.util.UUID.randomUUID().toString().take(8)}.tmp")
        try {
            if (supportsPosix) {
                Files.createFile(tmp, PosixFilePermissions.asFileAttribute(desiredPerms))
            } else {
                Files.createFile(tmp)
            }
            Files.writeString(
                tmp,
                content,
                StandardCharsets.UTF_8,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING
            )
            if (supportsPosix) {
                runCatching { Files.setPosixFilePermissions(tmp, desiredPerms) }
            }
            Files.move(tmp, normTarget, StandardCopyOption.REPLACE_EXISTING)
            if (supportsPosix) {
                runCatching { Files.setPosixFilePermissions(normTarget, desiredPerms) }
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    @JvmStatic
    fun renderSettingsXml(
        repoDomain: String,
        username: String? = null,
        password: String? = null
    ): String {
        val normalizedDomain = normalizeRepoDomain(repoDomain)
        val escapedDomain = StringUtil.escapeXmlEntities(normalizedDomain)
        val user = username?.trim().orEmpty()
        val pass = password.orEmpty()

        val authBlock = buildString {
            if (user.isNotEmpty()) {
                appendLine("            <username>${StringUtil.escapeXmlEntities(user)}</username>")
            }
            if (pass.isNotEmpty()) {
                appendLine("            <password>${StringUtil.escapeXmlEntities(pass)}</password>")
            }
        }

        return buildString {
            appendLine("""<settings xmlns="http://maven.apache.org/SETTINGS/1.2.0"""")
            appendLine("""          xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"""")
            appendLine("""          xsi:schemaLocation="http://maven.apache.org/SETTINGS/1.2.0 https://maven.apache.org/xsd/settings-1.2.0.xsd">""")
            appendLine("    <profiles>")
            appendLine("        <profile>")
            appendLine("            <id>jfrog</id>")
            appendLine("            <repositories>")
            appendLine("                <repository>")
            appendLine("                    <id>jfrog</id>")
            appendLine("                    <name>jfrog</name>")
            appendLine("                    <url>$escapedDomain/artifactory/repository/</url>")
            appendLine("                    <releases>")
            appendLine("                        <enabled>true</enabled>")
            appendLine("                        <updatePolicy>always</updatePolicy>")
            appendLine("                        <checksumPolicy>ignore</checksumPolicy>")
            appendLine("                    </releases>")
            appendLine("                    <snapshots>")
            appendLine("                        <enabled>true</enabled>")
            appendLine("                        <updatePolicy>always</updatePolicy>")
            appendLine("                        <checksumPolicy>ignore</checksumPolicy>")
            appendLine("                    </snapshots>")
            appendLine("                </repository>")
            appendLine("                <repository>")
            appendLine("                    <id>$YONYOU_PUBLIC_REPO_ID</id>")
            appendLine("                    <name>$YONYOU_PUBLIC_REPO_ID</name>")
            appendLine("                    <url>$YONYOU_PUBLIC_REPO_URL</url>")
            appendLine("                    <releases>")
            appendLine("                        <enabled>true</enabled>")
            appendLine("                        <checksumPolicy>ignore</checksumPolicy>")
            appendLine("                    </releases>")
            appendLine("                    <snapshots>")
            appendLine("                        <enabled>true</enabled>")
            appendLine("                        <checksumPolicy>ignore</checksumPolicy>")
            appendLine("                    </snapshots>")
            appendLine("                </repository>")
            appendLine("                <repository>")
            appendLine("                    <id>$YONYOU_REMOTE_CACHE_ID</id>")
            appendLine("                    <name>$YONYOU_REMOTE_CACHE_ID</name>")
            appendLine("                    <url>$YONYOU_REMOTE_CACHE_URL</url>")
            appendLine("                    <releases>")
            appendLine("                        <enabled>true</enabled>")
            appendLine("                        <checksumPolicy>ignore</checksumPolicy>")
            appendLine("                    </releases>")
            appendLine("                    <snapshots>")
            appendLine("                        <enabled>true</enabled>")
            appendLine("                        <checksumPolicy>ignore</checksumPolicy>")
            appendLine("                    </snapshots>")
            appendLine("                </repository>")
            appendLine("            </repositories>")
            appendLine("            <pluginRepositories>")
            appendLine("                <pluginRepository>")
            appendLine("                    <id>jfrog</id>")
            appendLine("                    <name>jfrog</name>")
            appendLine("                    <url>$escapedDomain/artifactory/repository</url>")
            appendLine("                    <releases>")
            appendLine("                        <enabled>true</enabled>")
            appendLine("                        <updatePolicy>always</updatePolicy>")
            appendLine("                        <checksumPolicy>ignore</checksumPolicy>")
            appendLine("                    </releases>")
            appendLine("                    <snapshots>")
            appendLine("                        <enabled>true</enabled>")
            appendLine("                        <updatePolicy>always</updatePolicy>")
            appendLine("                        <checksumPolicy>ignore</checksumPolicy>")
            appendLine("                    </snapshots>")
            appendLine("                </pluginRepository>")
            appendLine("                <pluginRepository>")
            appendLine("                    <id>$YONYOU_PUBLIC_REPO_ID</id>")
            appendLine("                    <name>$YONYOU_PUBLIC_REPO_ID</name>")
            appendLine("                    <url>$YONYOU_PUBLIC_REPO_URL</url>")
            appendLine("                    <releases>")
            appendLine("                        <enabled>true</enabled>")
            appendLine("                        <checksumPolicy>ignore</checksumPolicy>")
            appendLine("                    </releases>")
            appendLine("                    <snapshots>")
            appendLine("                        <enabled>true</enabled>")
            appendLine("                        <checksumPolicy>ignore</checksumPolicy>")
            appendLine("                    </snapshots>")
            appendLine("                </pluginRepository>")
            appendLine("            </pluginRepositories>")
            appendLine("        </profile>")
            appendLine("    </profiles>")
            appendLine("    <activeProfiles>")
            appendLine("        <activeProfile>jfrog</activeProfile>")
            appendLine("    </activeProfiles>")
            appendLine("    <servers>")
            appendLine("        <server>")
            appendLine("            <id>jfrog</id>")
            append(authBlock)
            appendLine("            <configuration>")
            appendLine("                <checksumPolicy>ignore</checksumPolicy>")
            appendLine("            </configuration>")
            appendLine("        </server>")
            appendLine("    </servers>")
            if (normalizedDomain.startsWith("http://", ignoreCase = true)) {
                appendLine("    <mirrors>")
                appendLine("        <!-- Maven 3.8.1+ (SETTINGS 1.2.0): 允许访问私有云 HTTP 私服，避免 maven-default-http-blocker 拦截 -->")
                appendLine("        <mirror>")
                appendLine("            <id>$HTTP_BLOCKER_MIRROR_ID</id>")
                appendLine("            <mirrorOf>external:dont-block-http</mirrorOf>")
                appendLine("            <name>Allow HTTP private cloud repositories</name>")
                appendLine("            <url>http://0.0.0.0/</url>")
                appendLine("            <blocked>false</blocked>")
                appendLine("        </mirror>")
                appendLine("    </mirrors>")
            }
            appendLine("</settings>")
        }
    }

    internal fun normalizeRepoDomain(rawDomain: String): String {
        val trimmed = rawDomain.trim().ifEmpty { BipProjectSettings.DEFAULT_MAVEN_REPO_DOMAIN }
        val withScheme = if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }
        return withScheme.trimEnd('/')
            .removeSuffix("/artifactory/repository")
            .trimEnd('/')
    }
}
