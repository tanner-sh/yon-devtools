package com.tanner.bip.script.action

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.tanner.bip.config.BipProjectSettings
import com.tanner.bip.script.ui.BipScriptDownloadDialog
import com.tanner.ui.UapNotifications

class BipDownloadScriptsAction : AnAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val settings = BipProjectSettings.getInstance(project)
        if (settings.effectiveWorkbenchOrigin().isBlank()) {
            UapNotifications.notifyMissingBipConfig(project)
            return
        }
        BipScriptDownloadDialog(project).show()
    }
}
