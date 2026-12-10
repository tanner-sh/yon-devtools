package com.tanner.ui

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAware
import com.tanner.base.YonProjectStackDetector

/**
 * Popup action group that automatically hides itself when none of its children are visible,
 * preventing empty grayed-out submenus in Project View right-click menus.
 */
open class CompactPopupActionGroup : DefaultActionGroup(), DumbAware {

    init {
        templatePresentation.isHideGroupIfEmpty = true
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isHideGroupIfEmpty = true
    }
}

/**
 * Project View right-click subgroup for YonBIP Flagship Edition.
 * Shown only when the active project is detected or configured as a YonBIP Flagship workspace,
 * avoiding cross-stack menu clutter inside classic UAP / NC65 / NCC projects.
 */
class BipProjectPopupActionGroup : CompactPopupActionGroup() {

    override fun update(e: AnActionEvent) {
        super.update(e)
        val visible = YonProjectStackDetector.isBipFlagshipProject(e.project)
        e.presentation.isEnabledAndVisible = visible
    }
}

/**
 * Opens the top-level `Settings -> Tools -> Yon DevTools` overview and workspace management page.
 */
class OpenYonOverviewSettingsAction : AnAction(), DumbAware {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        ShowSettingsUtil.getInstance().showSettingsDialog(project, YonDevToolsOverviewConfigurable::class.java)
    }
}
