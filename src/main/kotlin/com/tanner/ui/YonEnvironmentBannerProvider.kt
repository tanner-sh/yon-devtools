package com.tanner.ui

import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.EditorNotificationProvider
import com.intellij.ui.EditorNotifications
import com.tanner.base.ModuleRootUtil
import com.tanner.base.UapProjectEnvironment
import com.tanner.bip.config.BipDevConfigurable
import com.tanner.bip.config.BipProjectDetector
import com.tanner.bip.config.BipProjectSettings
import com.tanner.devconfig.UapDevConfigurable
import java.util.function.Function
import javax.swing.JComponent

class YonEnvironmentBannerProvider : EditorNotificationProvider, DumbAware {

    private data class FlagshipProbeCache(val timestampMs: Long, val isFlagship: Boolean)

    companion object {
        private val DISMISSED_KEY: Key<Boolean> = Key.create("yon.devtools.env.banner.dismissed")
        private val FLAGSHIP_CACHE_KEY: Key<FlagshipProbeCache> = Key.create("yon.devtools.env.banner.flagship.cache")
        private const val CACHE_TTL_MS: Long = 15_000L
    }

    override fun collectNotificationData(
        project: Project,
        file: VirtualFile
    ): Function<in FileEditor, out JComponent?>? {
        if (project.isDisposed || !file.isInLocalFileSystem || project.getUserData(DISMISSED_KEY) == true) {
            return null
        }

        val module = ModuleUtilCore.findModuleForFile(file, project)
        val moduleRoot = module?.let { ModuleRootUtil.findPrimaryContentRoot(it) }
        val isUapModule = moduleRoot?.findFileByRelativePath("META-INF/module.xml") != null
        if (isUapModule) {
            val ncHome = UapProjectEnvironment.getInstance(project)?.uapHomePath.orEmpty()
            if (ncHome.isBlank()) {
                return Function { editor ->
                    buildBanner(
                        project = project,
                        editor = editor,
                        message = YonDevToolsBundle.message("banner.uap.unconfigured"),
                        configurableClass = UapDevConfigurable::class.java
                    )
                }
            }
            return null
        }

        val bipSettings = BipProjectSettings.getInstance(project)
        bipSettings.hydrateFromVsCodeIfMissing(project)
        if (bipSettings.effectiveWorkbenchOrigin(project).isBlank() && isFlagshipCached(project)) {
            return Function { editor ->
                buildBanner(
                    project = project,
                    editor = editor,
                    message = YonDevToolsBundle.message("banner.bip.unconfigured"),
                    configurableClass = BipDevConfigurable::class.java
                )
            }
        }
        return null
    }

    private fun isFlagshipCached(project: Project): Boolean {
        val now = System.currentTimeMillis()
        val cached = project.getUserData(FLAGSHIP_CACHE_KEY)
        if (cached != null && now - cached.timestampMs <= CACHE_TTL_MS) {
            return cached.isFlagship
        }
        val detected = BipProjectDetector.isFlagshipProject(project)
        project.putUserData(FLAGSHIP_CACHE_KEY, FlagshipProbeCache(now, detected))
        return detected
    }

    private fun buildBanner(
        project: Project,
        editor: FileEditor,
        message: String,
        configurableClass: Class<out com.intellij.openapi.options.Configurable>
    ): EditorNotificationPanel {
        return EditorNotificationPanel(editor, EditorNotificationPanel.Status.Info).apply {
            text = message
            icon(UapIcons.ACTION_LOGO)
            createActionLabel(YonDevToolsBundle.message("banner.action.configure")) {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, configurableClass)
                project.putUserData(FLAGSHIP_CACHE_KEY, null)
                EditorNotifications.getInstance(project).updateAllNotifications()
            }
            createActionLabel(YonDevToolsBundle.message("banner.action.dismiss")) {
                project.putUserData(DISMISSED_KEY, true)
                EditorNotifications.getInstance(project).updateAllNotifications()
            }
        }
    }
}
