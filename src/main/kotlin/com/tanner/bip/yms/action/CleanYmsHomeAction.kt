package com.tanner.bip.yms.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.ui.Messages
import com.tanner.abs.AbstractAnAction
import com.tanner.bip.config.BipProjectSettings
import com.tanner.bip.yms.ChromeCdpLauncher
import com.tanner.bip.yms.YmsHomeDeployService
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications
import kotlin.io.path.exists

class CleanYmsHomeAction : AbstractAnAction(), DumbAware {

    private enum class CleanScope {
        YMS_ONLY,
        CHROME_ONLY,
        BOTH,
        CANCEL
    }

    override fun doAction(event: AnActionEvent) {
        val project = event.project ?: return
        val ymsHome = BipProjectSettings.getInstance(project).effectiveYmsHome(project)
        val chromeProfile = ChromeCdpLauncher.resolveProfileDirectory(project)
        val hasYms = ymsHome.exists()
        val hasChrome = chromeProfile.exists()

        if (!hasYms && !hasChrome) {
            UapNotifications.info(
                project,
                "无需清理",
                "本地 YMS Home 与联调 Chrome 缓存目录均尚未创建"
            )
            return
        }

        val scope: CleanScope = when {
            hasYms && hasChrome -> {
                val idx = Messages.showDialog(
                    project,
                    "检测到本地存在旗舰版联调缓存目录：\n" +
                        "• YMS Home：$ymsHome\n" +
                        "• 联调 Chrome 缓存：$chromeProfile\n\n" +
                        "请选择需要清理的范围：",
                    "清理旗舰版联调缓存",
                    arrayOf("仅清理 YMS Home", "仅清理联调 Chrome 缓存", "全部清理", "取消"),
                    0,
                    Messages.getQuestionIcon()
                )
                when (idx) {
                    0 -> CleanScope.YMS_ONLY
                    1 -> CleanScope.CHROME_ONLY
                    2 -> CleanScope.BOTH
                    else -> CleanScope.CANCEL
                }
            }
            hasYms -> {
                val confirmed = MessageDialogBuilder.yesNo(
                    "清理本地 YMS Home",
                    "确定要清空本地 YMS Home 目录下的所有已部署模块与缓存配置吗？\n目录：$ymsHome"
                ).yesText("确认清理").noText("取消").ask(project)
                if (confirmed) CleanScope.YMS_ONLY else CleanScope.CANCEL
            }
            else -> {
                val confirmed = MessageDialogBuilder.yesNo(
                    "清理联调 Chrome 缓存",
                    "确定要清理当前项目的独立联调 Chrome 浏览器缓存与会话数据吗？\n目录：$chromeProfile"
                ).yesText("确认清理").noText("取消").ask(project)
                if (confirmed) CleanScope.CHROME_ONLY else CleanScope.CANCEL
            }
        }

        if (scope == CleanScope.CANCEL) return

        UapBackgroundTasks.run(
            project = project,
            title = "正在清理旗舰版联调缓存…",
            backgroundWork = {
                val cleanedLabels = mutableListOf<String>()
                if (scope == CleanScope.CHROME_ONLY || scope == CleanScope.BOTH) {
                    ChromeCdpLauncher.cleanProjectChromeProfile(project)
                    cleanedLabels.add("联调 Chrome 缓存 ($chromeProfile)")
                }
                if (scope == CleanScope.YMS_ONLY || scope == CleanScope.BOTH) {
                    YmsHomeDeployService.cleanYmsHome(project, ymsHome)
                    cleanedLabels.add("YMS Home ($ymsHome)")
                }
                cleanedLabels
            },
            onSuccess = { labels ->
                UapNotifications.info(project, "清理完成", "已清理：${labels.joinToString("、")}")
            },
            errorNotificationTitle = "清理联调缓存失败"
        )
    }
}
