package com.tanner.devconfig.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.options.ShowSettingsUtil
import com.tanner.abs.AbstractAnAction
import com.tanner.devconfig.DevConfigDialog
import com.tanner.devconfig.UapDevConfigurable

/**
 * 集成环境配置按钮（直接打开 IDE 原生 Settings -> Tools -> Yon DevTools）
 */
class DevConfigAction : AbstractAnAction() {

    override fun doAction(event: AnActionEvent) {
        val project = event.project
        if (project != null && !project.isDisposed) {
            ShowSettingsUtil.getInstance().showSettingsDialog(project, UapDevConfigurable::class.java)
        } else {
            DevConfigDialog(null).show()
        }
    }
}
