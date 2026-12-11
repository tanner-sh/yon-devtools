package com.tanner.devconfig.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.tanner.abs.AbstractAnAction
import com.tanner.base.UapProjectEnvironment
import com.tanner.devconfig.util.SysConfigLauncher

/**
 * 运行 NC Home 下的 sysConfig 工具
 */
class RunSysConfigAction : AbstractAnAction() {

    override fun doAction(event: AnActionEvent) {
        val project = event.project
        val ncHomePath = UapProjectEnvironment.getInstance(project)?.uapHomePath
        SysConfigLauncher.launch(project = project, rawHomePath = ncHomePath)
    }
}
