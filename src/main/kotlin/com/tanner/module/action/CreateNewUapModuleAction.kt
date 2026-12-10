package com.tanner.module.action

import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnActionEvent
import com.tanner.abs.AbstractAnAction
import com.tanner.base.YonProjectStackDetector
import com.tanner.module.NewModuleDialog

/**
 * 新建 UAP 业务模块
 */
class CreateNewUapModuleAction : AbstractAnAction() {

    override fun doAction(event: AnActionEvent) {
        val dialog = NewModuleDialog(event)
        dialog.show()
    }

    override fun update(e: AnActionEvent) {
        val project = e.project
        if (project == null || project.isDisposed) {
            e.presentation.isEnabledAndVisible = false
            return
        }
        // 在纯 YonBIP 旗舰版工程的右键弹出 New 菜单中自动隐藏传统 UAP 模块创建项，避免跨栈混淆
        if (ActionPlaces.MAIN_MENU != e.place
            && YonProjectStackDetector.detectStack(project)
            == YonProjectStackDetector.ProjectStack.YONBIP_FLAGSHIP
        ) {
            e.presentation.isEnabledAndVisible = false
            return
        }
        e.presentation.isEnabledAndVisible = true
    }

}
