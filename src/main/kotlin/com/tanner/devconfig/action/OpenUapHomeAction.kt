package com.tanner.devconfig.action

import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.util.text.StringUtil
import com.tanner.abs.AbstractAnAction
import com.tanner.base.UapProjectEnvironment
import com.tanner.ui.UapNotifications
import java.io.File

/**
 * 打开uap目录
 */
class OpenUapHomeAction : AbstractAnAction() {

    override fun doAction(event: AnActionEvent) {
        val project = event.project
        val environment: UapProjectEnvironment? = UapProjectEnvironment.getInstance(project)
        val ncHomePath: String? = environment?.uapHomePath
        if (ncHomePath == null || StringUtil.isEmptyOrSpaces(ncHomePath)) {
            UapNotifications.notifyMissingNcHome(project, "请先配置 NC Home 目录后再打开")
            return
        }
        val homeDir = File(ncHomePath)
        if (!homeDir.exists()) {
            UapNotifications.notifyMissingNcHome(project, "当前配置的 NC Home 目录不存在：$ncHomePath")
            return
        }
        RevealFileAction.openDirectory(homeDir)
    }
}
