package com.tanner.bip.deps

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.project.Project
import org.jetbrains.idea.maven.project.MavenInSpecificPath
import org.jetbrains.idea.maven.project.MavenProjectsManager
import org.jetbrains.idea.maven.project.StaticResolvedMavenHomeType
import org.jetbrains.idea.maven.utils.MavenUtil
import java.io.File
import java.nio.file.Path

/**
 * Isolated bridge to IntelliJ's bundled Maven plugin (`org.jetbrains.idea.maven`).
 * Uses strictly cross-version stable APIs (2024.2 -> 2026.2+) and never mutates global `~/.m2/settings.xml`.
 */
object BipIdeaMavenBridge {

    private const val MAVEN_PLUGIN_ID = "org.jetbrains.idea.maven"

    @JvmStatic
    fun isMavenPluginActive(): Boolean {
        val id = PluginId.getId(MAVEN_PLUGIN_ID)
        return PluginManagerCore.isPluginInstalled(id) && !PluginManagerCore.isDisabled(id)
    }

    @JvmStatic
    fun bindProjectSettingsAndSync(project: Project, settingsXml: Path, downloadSources: Boolean = true): Boolean {
        if (!isMavenPluginActive()) {
            return false
        }
        return try {
            val manager = MavenProjectsManager.getInstance(project)
            manager.generalSettings.setUserSettingsFile(settingsXml.toAbsolutePath().toString())
            if (downloadSources) {
                manager.importingSettings.isDownloadSourcesAutomatically = true
            }
            manager.forceUpdateAllProjectsOrFindAllAvailablePomFiles()
            true
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun getProjectUserSettingsFile(project: Project): Path? {
        if (!isMavenPluginActive()) {
            return null
        }
        return try {
            val raw = MavenProjectsManager.getInstance(project).generalSettings.userSettingsFile
            raw.trim().takeIf { it.isNotEmpty() }?.let { File(it).toPath() }
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    fun resolveConfiguredLocalRepository(project: Project): Path? {
        if (!isMavenPluginActive()) {
            return null
        }
        return try {
            val manager = MavenProjectsManager.getInstance(project)
            val userSettings = manager.generalSettings.userSettingsFile
            val mavenHome = resolveIdeaMavenHome(project)?.toString()
            MavenUtil.resolveLocalRepository(null, mavenHome, userSettings).toPath()
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    fun resolveIdeaMavenHome(project: Project): Path? {
        if (!isMavenPluginActive()) {
            return null
        }
        return try {
            val generalSettings = MavenProjectsManager.getInstance(project).generalSettings
            when (val homeType = generalSettings.mavenHomeType) {
                is MavenInSpecificPath -> homeType.mavenHome.takeIf { it.isNotBlank() }?.let { File(it).toPath() }
                is StaticResolvedMavenHomeType -> MavenUtil.getMavenHomeFile(homeType)?.toPath()
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
    }
}
