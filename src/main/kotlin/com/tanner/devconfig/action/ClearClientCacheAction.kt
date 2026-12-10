package com.tanner.devconfig.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.tanner.abs.AbstractAnAction
import com.tanner.base.YonDevToolsPaths
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications
import java.nio.file.Files
import java.nio.file.Path

/**
 * 清除客户端缓存
 */
class ClearClientCacheAction : AbstractAnAction() {

    override fun doAction(event: AnActionEvent) {
        val cacheDir = Path.of(System.getProperty("user.home"), "NCCACHE")
        val project = event.project
        UapBackgroundTasks.run(
            project = project,
            title = "正在清除 NC 客户端缓存…",
            cancellable = false,
            backgroundWork = {
                if (Files.exists(cacheDir)) {
                    YonDevToolsPaths.deleteRecursivelyQuietly(cacheDir)
                    if (Files.exists(cacheDir)) {
                        throw IllegalStateException("无法删除目录: $cacheDir")
                    }
                }
                true
            },
            onSuccess = {
                UapNotifications.info(project, "客户端缓存已清除", "已清理用户目录下的 NCCACHE 缓存")
            },
            errorNotificationTitle = "清除客户端缓存失败"
        )
    }
}
