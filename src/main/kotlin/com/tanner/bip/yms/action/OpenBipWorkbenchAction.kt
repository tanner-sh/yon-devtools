package com.tanner.bip.yms.action

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.tanner.bip.config.BipProjectSettings
import com.tanner.bip.yms.ChromeCdpLauncher
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications

class OpenBipWorkbenchAction : AnAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val settings = BipProjectSettings.getInstance(project)
        if (settings.effectiveWorkbenchOrigin(project).isBlank()) {
            UapNotifications.notifyMissingBipConfig(project)
            return
        }

        UapBackgroundTasks.run(
            project = project,
            title = "正在启动独立联调 Chrome 并通过 CDP 注入 RDBGA Cookie…",
            backgroundWork = {
                ChromeCdpLauncher.openWorkbenchWithRdbga(project)
            },
            onSuccess = { outcome ->
                val modeDesc = if (outcome.reusedExistingChrome) "已复用独立联调实例" else "已拉起独立联调实例"
                val routeDesc = if (outcome.plainRdbga.isNotBlank()) {
                    "已写入 rdbga: ${outcome.plainRdbga}（工作台登录态 Cookie 将自动实时同步至 127.0.0.1 / localhost）"
                } else {
                    "当前未检测到启用微服务，已清空 rdbga Cookie（工作台登录态 Cookie 将自动实时同步至 127.0.0.1 / localhost）"
                }
                UapNotifications.info(
                    project,
                    "联调工作台已就绪 ($modeDesc, CDP:${outcome.debugPort})",
                    routeDesc
                )
            },
            errorNotificationTitle = "打开联调工作台失败"
        )
    }
}
