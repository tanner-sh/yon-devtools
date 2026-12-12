package com.tanner.bip.deps

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.tanner.base.YonDevToolsPaths
import com.tanner.bip.config.BipCredentialStore
import com.tanner.bip.config.BipProjectSettings
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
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
    private val LEGACY_SETTINGS_NS_REGEX = Regex("http://maven\\.apache\\.org/SETTINGS/1\\.[01]\\.0")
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
            Files.writeString(managedSettings, raw, StandardCharsets.UTF_8)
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
        val upgradedSchema = sanitizedXml.contains("SETTINGS/1.2.0") && !rawXml.contains("SETTINGS/1.2.0")
        ensureWorkDirGitignoreIfInsideWorkDir(managedFallbackTarget)
        Files.createDirectories(managedFallbackTarget.parent)
        Files.writeString(managedFallbackTarget, sanitizedXml, StandardCharsets.UTF_8)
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
            Files.writeString(settingsFile, updated, StandardCharsets.UTF_8)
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
            val creds = BipCredentialStore.getMavenRepoCredentials(project)
            syncCredentialsInManagedSettingsXml(targetPath, creds?.first, creds?.second)
        }
        return targetPath
    }

    /**
     * Synchronizes ONLY the plugin-managed `<server><id>jfrog</id>...</server>` credentials inside
     * `.yon-devtools/maven/settings.xml` whenever credentials are updated or cleared, preserving any
     * other user-defined `<server>` entries and never touching non-managed project XML files.
     */
    @JvmStatic
    fun syncExistingManagedSettingsCredentials(project: Project): Boolean {
        val basePath = project.basePath?.takeIf { it.isNotBlank() } ?: return false
        val managedPath = YonDevToolsPaths.projectMavenSettingsPath(Paths.get(basePath))
        if (!managedPath.isRegularFile()) return false
        val creds = BipCredentialStore.getMavenRepoCredentials(project)
        return syncCredentialsInManagedSettingsXml(managedPath, creds?.first, creds?.second)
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
    internal fun updateJfrogServerCredentialsInXml(
        xmlContent: String,
        username: String?,
        password: String?
    ): String {
        val cleanUser = username?.trim().orEmpty()
        val cleanPass = password.orEmpty()
        val serverBlockRegex = Regex("(?s)<server\\b[^>]*>.*?</server>")
        val idTagRegex = Regex("(?s)<id>\\s*jfrog\\s*</id>")
        val usernameLineRegex = Regex("(?m)^[ \\t]*<username>.*?</username>[ \\t]*\\r?\\n?")
        val passwordLineRegex = Regex("(?m)^[ \\t]*<password>.*?</password>[ \\t]*\\r?\\n?")

        return serverBlockRegex.replace(xmlContent) { match ->
            val block = match.value
            if (!idTagRegex.containsMatchIn(block)) {
                return@replace block
            }
            val idMatch = idTagRegex.find(block) ?: return@replace block
            val indentMatch = Regex("(?m)^([ \\t]*)<id>\\s*jfrog\\s*</id>").find(block)
            val indent = indentMatch?.groupValues?.get(1) ?: "            "
            val stripped = block
                .replace(usernameLineRegex, "")
                .replace(passwordLineRegex, "")

            if (cleanUser.isEmpty() && cleanPass.isEmpty()) {
                return@replace stripped
            }
            val authLines = buildString {
                if (cleanUser.isNotEmpty()) {
                    append('\n').append(indent).append("<username>")
                        .append(StringUtil.escapeXmlEntities(cleanUser)).append("</username>")
                }
                if (cleanPass.isNotEmpty()) {
                    append('\n').append(indent).append("<password>")
                        .append(StringUtil.escapeXmlEntities(cleanPass)).append("</password>")
                }
            }
            val strippedIdMatch = idTagRegex.find(stripped) ?: return@replace stripped
            stripped.substring(0, strippedIdMatch.range.last + 1) +
                authLines +
                stripped.substring(strippedIdMatch.range.last + 1)
        }
    }

    private fun writeSettingsAtomically(targetPath: Path, content: String) {
        val normTarget = targetPath.toAbsolutePath().normalize()
        val parent = normTarget.parent ?: throw IllegalStateException("无效 Maven settings 路径: $targetPath")
        Files.createDirectories(parent)
        val tmp = parent.resolve(".${normTarget.fileName}.${java.util.UUID.randomUUID().toString().take(8)}.tmp")
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8)
            Files.move(tmp, normTarget, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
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
