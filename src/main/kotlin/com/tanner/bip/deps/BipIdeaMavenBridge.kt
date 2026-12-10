package com.tanner.bip.deps

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowManager
import com.tanner.base.XmlUtil
import org.jetbrains.idea.maven.project.MavenInSpecificPath
import org.jetbrains.idea.maven.project.MavenProjectsManager
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * Isolated bridge to IntelliJ's bundled Maven plugin (`org.jetbrains.idea.maven`).
 * Discovers nested backend root `pom.xml` files (e.g. `<workspace>/<app>-be/pom.xml`) and registers
 * them into IDEA's `MavenProjectsManager` without touching global `~/.m2/settings.xml`.
 */
object BipIdeaMavenBridge {

    private const val MAVEN_PLUGIN_ID = "org.jetbrains.idea.maven"

    data class MavenSyncOutcome(
        val mavenPluginActive: Boolean,
        val discoveredRootPoms: List<Path>,
        val newlyRegisteredCount: Int
    )

    @JvmStatic
    fun isMavenPluginActive(): Boolean {
        val id = PluginId.getId(MAVEN_PLUGIN_ID)
        return PluginManagerCore.isPluginInstalled(id) && !PluginManagerCore.isDisabled(id)
    }

    @JvmStatic
    fun bindProjectSettingsAndSync(
        project: Project,
        settingsXml: Path,
        downloadSources: Boolean = true,
        rootPomPaths: List<Path> = emptyList()
    ): MavenSyncOutcome {
        val poms = rootPomPaths.ifEmpty {
            project.basePath?.let { BipMavenSettingsService.discoverRootPomFiles(File(it).toPath()) }.orEmpty()
        }
        if (!isMavenPluginActive()) {
            return MavenSyncOutcome(
                mavenPluginActive = false,
                discoveredRootPoms = poms,
                newlyRegisteredCount = 0
            )
        }

        val lfs = LocalFileSystem.getInstance()
        lfs.refreshAndFindFileByNioFile(settingsXml)
        val pomVirtualFiles = poms.mapNotNull { pom ->
            lfs.refreshAndFindFileByNioFile(pom)
        }

        var newlyRegistered = 0
        val edtTask = Runnable {
            if (project.isDisposed) return@Runnable
            val manager = MavenProjectsManager.getInstance(project)
            manager.generalSettings.setUserSettingsFile(settingsXml.toAbsolutePath().toString())
            manager.forceUpdateSnapshots = true
            if (downloadSources) {
                manager.importingSettings.isDownloadSourcesAutomatically = true
            }

            val unmanaged: List<VirtualFile> = pomVirtualFiles.filter { !manager.isManagedFile(it) }
            val hadExistingProjects = manager.isMavenizedProject
            newlyRegistered = unmanaged.size

            if (unmanaged.isNotEmpty()) {
                manager.addManagedFilesOrUnignore(unmanaged)
            }
            if (hadExistingProjects || unmanaged.isEmpty()) {
                manager.forceUpdateAllProjectsOrFindAllAvailablePomFiles()
            }

            // Bring up IDEA's Build (Sync) tool window so live Maven sync progress is immediately visible
            if (pomVirtualFiles.isNotEmpty() || hadExistingProjects) {
                ToolWindowManager.getInstance(project).getToolWindow("Build")?.show(null)
            }
        }

        return try {
            val app = ApplicationManager.getApplication()
            if (app.isDispatchThread) {
                edtTask.run()
            } else {
                app.invokeAndWait(edtTask)
            }
            MavenSyncOutcome(
                mavenPluginActive = true,
                discoveredRootPoms = poms,
                newlyRegisteredCount = newlyRegistered
            )
        } catch (_: Throwable) {
            MavenSyncOutcome(
                mavenPluginActive = false,
                discoveredRootPoms = poms,
                newlyRegisteredCount = 0
            )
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
        val candidateSettings = getProjectUserSettingsFile(project)?.takeIf { it.isRegularFile() }
            ?: BipMavenSettingsService.resolveProjectSettingsXmlPath(project).takeIf { it.isRegularFile() }
            ?: Paths.get(System.getProperty("user.home").orEmpty(), ".m2", "settings.xml").takeIf { it.isRegularFile() }
            ?: return null
        return readLocalRepositoryFromSettingsXml(candidateSettings)
    }

    private fun readLocalRepositoryFromSettingsXml(settingsXml: Path): Path? {
        return try {
            Files.newInputStream(settingsXml).use { input ->
                val doc = XmlUtil.parseWithRestrictedDoctype(input)
                val nodes = doc.documentElement?.getElementsByTagName("localRepository") ?: return null
                for (i in 0 until nodes.length) {
                    val node = nodes.item(i)
                    if (node.parentNode == doc.documentElement) {
                        val raw = node.textContent?.trim().orEmpty()
                        if (raw.isNotEmpty()) {
                            return expandUserHome(raw)
                        }
                    }
                }
                null
            }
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
                is MavenInSpecificPath -> homeType.mavenHome.takeIf { it.isNotBlank() }?.let { expandUserHome(it) }
                else -> resolveBundledMaven3Home()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveBundledMaven3Home(): Path? {
        val roots = listOfNotNull(
            runCatching { Paths.get(PathManager.getPreInstalledPluginsPath()) }.getOrNull(),
            runCatching { Paths.get(PathManager.getPluginsPath()) }.getOrNull()
        )
        for (root in roots) {
            for (dirName in listOf("maven", "maven-plugin")) {
                val candidate = root.resolve(dirName).resolve("lib").resolve("maven3")
                if (candidate.isDirectory()) {
                    return candidate
                }
            }
        }
        return null
    }

    private fun expandUserHome(rawPath: String): Path {
        val userHome = System.getProperty("user.home").orEmpty()
        val expanded = rawPath
            .replace("\${user.home}", userHome)
            .replace("\${env.HOME}", userHome)
        return File(expanded).toPath()
    }
}
