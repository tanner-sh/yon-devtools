package com.tanner.bip.deps

import com.intellij.openapi.project.Project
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

    /**
     * Scans the workspace (up to [maxDepth]) for top-level Maven aggregator/root `pom.xml` files.
     * Supports YonBIP multi-directory workspaces where `pom.xml` sits inside `<workspace>/<app>-be/pom.xml`
     * instead of `<workspace>/pom.xml`. Once a directory containing `pom.xml` is found, its child
     * submodules are skipped because Maven imports `<modules>` from the parent reactor POM automatically.
     */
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
                currentlyBound != null && currentlyBound.startsWith(root) -> currentlyBound
                rootSettings.isRegularFile() && !yoncodeSettings.isRegularFile() -> rootSettings
                else -> ensureYoncodeSettingsXml(project, overwrite = false)
            }
        } else {
            ensureYoncodeSettingsXml(project, overwrite = true)
        }

        BipIdeaMavenBridge.bindProjectSettingsAndSync(project, chosenPath, downloadSources = true)
        return chosenPath
    }

    @JvmStatic
    fun ensureYoncodeSettingsXml(project: Project, overwrite: Boolean): Path {
        val basePath = project.basePath ?: throw IllegalStateException("未找到项目根目录")
        val targetPath = Paths.get(basePath, RELATIVE_SETTINGS_DIR, SETTINGS_FILE_NAME)
        if (overwrite || !targetPath.exists()) {
            val settings = BipProjectSettings.getInstance(project).state
            val creds = BipCredentialStore.getMavenRepoCredentials(project)
            val xml = renderSettingsXml(
                repoDomain = settings.mavenRepoDomain,
                username = creds?.first,
                password = creds?.second
            )
            Files.createDirectories(targetPath.parent)
            Files.writeString(targetPath, xml, StandardCharsets.UTF_8)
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
        return withScheme.trimEnd('/').removeSuffix("/artifactory/repository")
    }
}
