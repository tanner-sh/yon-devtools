package com.tanner.bip.deps

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.text.StringUtil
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

    const val RELATIVE_SETTINGS_DIR: String = ".yoncode"
    const val SETTINGS_FILE_NAME: String = "settings.xml"

    private val LOCAL_REPO_TAG_REGEX = Regex("<localRepository>\\s*([^<]+?)\\s*</localRepository>", RegexOption.DOT_MATCHES_ALL)
    private val REPO_URL_TAG_REGEX = Regex("<url>\\s*(https?://[^<]+?)\\s*</url>", RegexOption.IGNORE_CASE)
    private val HTTP_REPO_URL_TAG_REGEX = Regex("<url>\\s*http://(?!0\\.0\\.0\\.0)[^<]+?\\s*</url>", RegexOption.IGNORE_CASE)
    private const val HTTP_BLOCKER_MIRROR_ID: String = "maven-default-http-blocker"
    private const val YONYOU_PUBLIC_REPO_ID: String = "yonyou-public"
    private const val YONYOU_PUBLIC_REPO_URL: String = "https://repo.yyrd.com/artifactory/yonyou-public/"
    private const val YONYOU_REMOTE_CACHE_ID: String = "maven-yonyou-remote-cache"
    private const val YONYOU_REMOTE_CACHE_URL: String = "https://repo.yyrd.com/artifactory/maven-yonyou-remote-cache/"

    private val IGNORED_POM_SCAN_DIRS = setOf(
        ".git",
        ".idea",
        ".vscode",
        ".yoncode",
        "node_modules",
        "target",
        "build",
        "dist",
        "yms-home",
        "web-home",
        "disks",
        "disk",
        "docs",
        "sql",
        "yonyoucloud-buildproduct",
        "NGINX_OSS"
    )

    data class SanitizedRootSettings(
        val effectiveSettingsPath: Path,
        val strippedForeignLocalRepo: String?
    )

    @JvmStatic
    fun resolveProjectSettingsXmlPath(project: Project): Path {
        BipIdeaMavenBridge.getProjectUserSettingsFile(project)
            ?.takeIf { it.isRegularFile() }
            ?.let { return it }

        val basePath = project.basePath ?: "."
        val root = Paths.get(basePath)
        val rootSettings = root.resolve(SETTINGS_FILE_NAME)
        val yoncodeSettings = root.resolve(RELATIVE_SETTINGS_DIR).resolve(SETTINGS_FILE_NAME)
        return when {
            yoncodeSettings.isRegularFile() -> yoncodeSettings
            rootSettings.isRegularFile() -> rootSettings
            else -> yoncodeSettings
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
                        if (name.startsWith(".") || name in IGNORED_POM_SCAN_DIRS) {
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
        val yoncodeSettings = root.resolve(RELATIVE_SETTINGS_DIR).resolve(SETTINGS_FILE_NAME)

        val chosenPath = if (!overwriteExisting) {
            val currentlyBound = BipIdeaMavenBridge.getProjectUserSettingsFile(project)?.takeIf { it.isRegularFile() }
            when {
                currentlyBound != null && currentlyBound.startsWith(root) -> {
                    if (currentlyBound == rootSettings) {
                        prepareUsableRootSettingsXml(rootSettings, yoncodeSettings).effectiveSettingsPath
                    } else {
                        upgradeExistingSettingsInPlace(currentlyBound)
                        currentlyBound
                    }
                }
                rootSettings.isRegularFile() && !yoncodeSettings.isRegularFile() ->
                    prepareUsableRootSettingsXml(rootSettings, yoncodeSettings).effectiveSettingsPath
                else -> ensureYoncodeSettingsXml(project, overwrite = false)
            }
        } else {
            ensureYoncodeSettingsXml(project, overwrite = true)
        }

        BipIdeaMavenBridge.bindProjectSettingsAndSync(project, chosenPath, downloadSources = true)
        return chosenPath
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
        // Check if root settings.xml has a private artifactory domain
        val basePath = project.basePath
        if (!basePath.isNullOrBlank()) {
            val rootSettings = Paths.get(basePath, SETTINGS_FILE_NAME)
            if (rootSettings.isRegularFile()) {
                val extracted = extractRepoDomainFromSettingsXml(
                    runCatching { Files.readString(rootSettings, StandardCharsets.UTF_8) }.getOrNull()
                )
                if (!extracted.isNullOrBlank()) {
                    return normalizeRepoDomain(extracted)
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
     * Checks whether `rootSettings` contains a hardcoded `<localRepository>` from another colleague's machine
     * (e.g. `/Users/zy/...` on macOS or `D:\...` on Unix), OR declares plain `http://` repositories without
     * overriding Maven 3.8.1+/3.9+'s `maven-default-http-blocker`. Clones a sanitized copy into
     * `.yoncode/settings.xml` so git-tracked `settings.xml` remains untouched.
     */
    @JvmStatic
    fun prepareUsableRootSettingsXml(
        rootSettings: Path,
        yoncodeFallbackTarget: Path
    ): SanitizedRootSettings {
        val rawXml = Files.readString(rootSettings, StandardCharsets.UTF_8)
        val localRepoMatch = LOCAL_REPO_TAG_REGEX.find(rawXml)
        val declaredRepo = localRepoMatch?.groupValues?.get(1)?.trim()
        val invalidLocalRepo = declaredRepo != null && !isLocalRepositoryPathUsable(declaredRepo)
        val needsHttpUnblock = requiresHttpBlockerOverride(rawXml)
        val needsYonyouPublicFallback = requiresYonyouPublicFallback(rawXml)

        if (!invalidLocalRepo && !needsHttpUnblock && !needsYonyouPublicFallback) {
            return SanitizedRootSettings(rootSettings, null)
        }

        var sanitizedXml = if (invalidLocalRepo) rawXml.replace(LOCAL_REPO_TAG_REGEX, "") else rawXml
        if (needsYonyouPublicFallback) {
            sanitizedXml = injectYonyouPublicFallbackRepos(sanitizedXml)
        }
        if (needsHttpUnblock) {
            sanitizedXml = injectHttpBlockerMirrorOverride(sanitizedXml)
        }
        Files.createDirectories(yoncodeFallbackTarget.parent)
        Files.writeString(yoncodeFallbackTarget, sanitizedXml, StandardCharsets.UTF_8)
        return SanitizedRootSettings(yoncodeFallbackTarget, if (invalidLocalRepo) declaredRepo else null)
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
        <mirror>
            <id>$HTTP_BLOCKER_MIRROR_ID</id>
            <mirrorOf>external:dont-block-http</mirrorOf>
            <name>Allow HTTP private cloud repositories</name>
            <url>http://0.0.0.0/</url>
            <blocked>false</blocked>
        </mirror>
        """.trimIndent().prependIndent("        ")

        return if (xmlContent.contains("</mirrors>")) {
            xmlContent.replaceFirst("</mirrors>", "$mirrorEntry\n    </mirrors>")
        } else if (xmlContent.contains("</settings>")) {
            val block = "    <mirrors>\n$mirrorEntry\n    </mirrors>\n</settings>"
            xmlContent.replaceFirst("</settings>", block)
        } else {
            xmlContent
        }
    }

    private fun upgradeExistingSettingsInPlace(settingsFile: Path) {
        if (!settingsFile.isRegularFile()) return
        val raw = runCatching { Files.readString(settingsFile, StandardCharsets.UTF_8) }.getOrNull() ?: return
        var updated = raw
        if (requiresYonyouPublicFallback(updated)) {
            updated = injectYonyouPublicFallbackRepos(updated)
        }
        if (requiresHttpBlockerOverride(updated)) {
            updated = injectHttpBlockerMirrorOverride(updated)
        }
        if (updated != raw) {
            Files.writeString(settingsFile, updated, StandardCharsets.UTF_8)
        }
    }

    @JvmStatic
    fun isLocalRepositoryPathUsable(rawPath: String): Boolean {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return true
        // Windows drive path on Unix/macOS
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

    /**
     * Deletes cached `*.lastUpdated` and `resolver-status.properties` failure markers under `com/yonyou`
     * so switching from a wrong repository (e.g. public `repo.yyrd.com` 404) to a private Artifactory
     * retries artifact resolution immediately without waiting 24 hours.
     */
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
    fun ensureYoncodeSettingsXml(project: Project, overwrite: Boolean): Path {
        val basePath = project.basePath ?: throw IllegalStateException("未找到项目根目录")
        val targetPath = Paths.get(basePath, RELATIVE_SETTINGS_DIR, SETTINGS_FILE_NAME)
        if (overwrite || !targetPath.exists()) {
            val effectiveDomain = resolveRecommendedMavenRepoDomain(project)
            val creds = BipCredentialStore.getMavenRepoCredentials(project)
            val xml = renderSettingsXml(
                repoDomain = effectiveDomain,
                username = creds?.first,
                password = creds?.second
            )
            Files.createDirectories(targetPath.parent)
            Files.writeString(targetPath, xml, StandardCharsets.UTF_8)
        } else {
            upgradeExistingSettingsInPlace(targetPath)
        }
        return targetPath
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

        val authBlock = if (user.isNotEmpty() || pass.isNotEmpty()) {
            """
            <username>${StringUtil.escapeXmlEntities(user)}</username>
            <password>${StringUtil.escapeXmlEntities(pass)}</password>
            """.trimIndent().prependIndent("            ") + "\n"
        } else {
            ""
        }

        return buildString {
            appendLine("""<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0"""")
            appendLine("""          xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"""")
            appendLine("""          xsi:schemaLocation="http://maven.apache.org/SETTINGS/1.0.0 http://maven.apache.org/xsd/settings-1.0.0.xsd">""")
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
