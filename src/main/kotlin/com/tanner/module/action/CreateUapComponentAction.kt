package com.tanner.module.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.tanner.abs.AbstractAnAction
import com.tanner.module.NewComponentDialog
import com.tanner.ui.UapNotifications

/**
 * 新建uap组件
 */
class CreateUapComponentAction : AbstractAnAction() {

    override fun doAction(event: AnActionEvent) {
        if (!isUapMoudle(event)) {
            UapNotifications.warn(
                event.project, "请选择 UAP 模块根目录",
                "需在包含 META-INF/module.xml 的模块根目录下创建 UAP 组件"
            )
            return
        }
        val dialog = NewComponentDialog(event)
        dialog.show()
    }

    override fun update(e: AnActionEvent) {
        val file = getSelectFile(e)
        val module = getSelectModule(e)
        val flag = file != null
                && file.isDirectory
                && module != null
                && module.name == file.name
                && file.findFileByRelativePath("META-INF/module.xml") != null
        e.presentation.isEnabledAndVisible = flag
    }

}
