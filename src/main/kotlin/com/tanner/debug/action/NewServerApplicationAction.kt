package com.tanner.debug.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.util.text.StringUtil
import com.tanner.abs.AbstractAnAction
import com.tanner.debug.util.CreatApplicationConfigurationUtil
import com.tanner.ui.UapNotifications

class NewServerApplicationAction : AbstractAnAction() {

    override fun doAction(event: AnActionEvent) {
        try {
            CreatApplicationConfigurationUtil.createApplicationConfiguration(event, true)
            UapNotifications.info(event.project, "运行配置已创建", "已生成 UAP 服务端 (Server) 启动配置")
        } catch (e: Exception) {
            val message = e.message
            UapNotifications.error(
                event.project, "创建服务端运行配置失败",
                if (message == null || StringUtil.isEmptyOrSpaces(message)) "请先检查 NC Home 配置" else message
            )
        }
    }

    override fun update(e: AnActionEvent) {
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        val flag = isModuleChild(file, e)
        e.presentation.isEnabledAndVisible = flag
    }

}
