package com.tanner.bip.yms.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.tanner.abs.AbstractAnAction
import com.tanner.bip.config.BipProjectSettings
import com.tanner.bip.yms.YmsConfigSyncService
import com.tanner.bip.yms.YmsHomeDeployService
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications

class SyncYmsConfigAction : AbstractAnAction(), DumbAware {

    override fun doAction(event: AnActionEvent) {
        val project = event.project ?: return
        val settings = BipProjectSettings.getInstance(project)
        if (!settings.isPlatformConfigured(project)) {
            UapNotifications.notifyMissingBipConfig(project)
            return
        }
        val ymsHome = settings.effectiveYmsHome(project)

        UapBackgroundTasks.run(
            project = project,
            title = "正在同步 YonBIP 旗舰版平台配置与 SSL 证书…",
            backgroundWork = {
                val deployed = YmsHomeDeployService.scanDeployedModules(ymsHome)
                val selectedSet = settings.state.selectedModules.toSet()
                val active = if (selectedSet.isNotEmpty()) {
                    deployed.filter { it.name in selectedSet }.ifEmpty { deployed }
                } else {
                    deployed
                }
                YmsConfigSyncService.syncAllToYmsHome(
                    project = project,
                    ymsHome = ymsHome,
                    localModules = active,
                    forceRefreshCacerts = true
                )
            },
            onSuccess = { summary ->
                summary.warnings.forEach { w -> UapNotifications.warn(project, "配置同步提示", w) }
                val cacertsSuffix = if (summary.cacertsUpdated) " 及 cacerts 信任库" else "（cacerts 信任库沿用现有文件）"
                UapNotifications.notifyFileExported(
                    project,
                    "YMS 平台配置同步完成",
                    "已更新 ${summary.writtenFiles.joinToString(", ")}$cacertsSuffix",
                    summary.configDir.toFile()
                )
            },
            errorNotificationTitle = "同步 YMS 平台配置失败"
        )
    }
}
