package com.tanner.bip.yms.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.tanner.abs.AbstractAnAction
import com.tanner.bip.yms.ui.YmsLaunchDialog

class YmsLaunchCenterAction : AbstractAnAction(), DumbAware {

    override fun doAction(event: AnActionEvent) {
        val project = event.project ?: return
        YmsLaunchDialog(project).show()
    }
}
