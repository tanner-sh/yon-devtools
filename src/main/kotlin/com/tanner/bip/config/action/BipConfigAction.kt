package com.tanner.bip.config.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAware
import com.tanner.abs.AbstractAnAction
import com.tanner.bip.config.BipDevConfigurable

class BipConfigAction : AbstractAnAction(), DumbAware {

    override fun doAction(event: AnActionEvent) {
        val project = event.project ?: return
        ShowSettingsUtil.getInstance().showSettingsDialog(project, BipDevConfigurable::class.java)
    }
}
