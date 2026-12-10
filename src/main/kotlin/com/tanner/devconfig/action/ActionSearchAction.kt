package com.tanner.devconfig.action

import com.intellij.ide.actions.searcheverywhere.SearchEverywhereManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.util.text.StringUtil
import com.tanner.actionsearch.UapActionSearchEverywhereContributor
import com.tanner.base.UapProjectEnvironment
import com.tanner.ui.UapNotifications

class ActionSearchAction : AnAction(), DumbAware {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val environment: UapProjectEnvironment? = UapProjectEnvironment.getInstance(project)
        if (environment == null || StringUtil.isEmptyOrSpaces(environment.uapHomePath)) {
            UapNotifications.notifyMissingNcHome(project, "请先配置 NC Home 后再检索 NCC Action")
            return
        }
        SearchEverywhereManager.getInstance(project)
            .show(UapActionSearchEverywhereContributor.CONTRIBUTOR_ID, "", e)
    }

}
