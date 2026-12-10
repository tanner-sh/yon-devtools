package com.tanner.bip.deps

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.tanner.bip.config.BipCredentialStore
import com.tanner.bip.config.BipProjectSettings
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile

object BipMavenSettingsService {

    const val RELATIVE_SETTINGS_DIR: String = ".yoncode"
    const val SETTINGS_FILE_NAME: String = "settings.xml"

    @JvmStatic
    fun resolveProjectSettingsXmlPath(project: Project): Path {
        val basePath = project.basePath ?: "."
        val root = Paths.get(basePath)
        val yoncodeSettings = root.resolve(RELATIVE_SETTINGS_DIR).resolve(SETTINGS_FILE_NAME)
        if (yoncodeSettings.isRegularFile()) {
            return yoncodeSettings
        }
        val rootSettings = root.resolve(SETTINGS_FILE_NAME)
        if (rootSettings.isRegularFile()) {
            return rootSettings
        }
        return yoncodeSettings
    }

    @JvmStatic
    fun ensureAndBindProjectMavenSettings(
        project: Project,
        overwriteExisting: Boolean = false
    ): Path {
        val basePath = project.basePath ?: throw IllegalStateException("未找到项目根目录")
        val targetPath = Paths.get(basePath, RELATIVE_SETTINGS_DIR, SETTINGS_FILE_NAME)
        if (overwriteExisting || !targetPath.exists()) {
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
        BipIdeaMavenBridge.bindProjectSettingsAndSync(project, targetPath, downloadSources = true)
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
