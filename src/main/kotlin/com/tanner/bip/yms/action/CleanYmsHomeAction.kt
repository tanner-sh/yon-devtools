package com.tanner.bip.yms.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.ui.MessageDialogBuilder
import com.tanner.abs.AbstractAnAction
import com.tanner.bip.config.BipProjectSettings
import com.tanner.bip.yms.YmsHomeDeployService
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications
import kotlin.io.path.exists

class CleanYmsHomeAction : AbstractAnAction(), DumbAware {

    override fun doAction(event: AnActionEvent) {
        val project = event.project ?: return
        val ymsHome = BipProjectSettings.getInstance(project).effectiveYmsHome(project)
        if (!ymsHome.exists()) {
            UapNotifications.info(project, "无需清理", "本地 YMS Home 目录尚未创建：$ymsHome")
            return
        }
        val confirmed = MessageDialogBuilder.yesNo(
            "清理本地 YMS Home",
            "确定要清空本地 YMS Home 目录下的所有已部署模块与缓存配置吗？\n目录：$ymsHome"
        ).yesText("确认清理").noText("取消").ask(project)
        if (!confirmed) return

        UapBackgroundTasks.run(
            project = project,
            title = "正在清理本地 YMS Home…",
            backgroundWork = {
                YmsHomeDeployService.cleanYmsHome(project, ymsHome)
            },
            onSuccess = {
                UapNotifications.info(project, "清理完成", "已清空本地 YMS Home：$ymsHome")
            },
            errorNotificationTitle = "清理 YMS Home 失败"
        )
    }
}
