package com.tanner.ui

import com.intellij.ide.actions.RevealFileAction
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageType
import com.intellij.openapi.ui.popup.Balloon
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.awt.RelativePoint
import com.tanner.bip.config.BipDevConfigurable
import com.tanner.devconfig.UapDevConfigurable
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.ui.Messages
import java.awt.datatransfer.StringSelection
import java.io.File
import javax.swing.JComponent

object UapNotifications {

    const val GROUP_ID: String = "Yon DevTools"
    const val SETTINGS_DISPLAY_NAME: String = UapDevConfigurable.DISPLAY_NAME
    const val BIP_SETTINGS_DISPLAY_NAME: String = BipDevConfigurable.DISPLAY_NAME

    @JvmStatic
    fun info(project: Project?, title: String, content: String) {
        notify(project, title, content, NotificationType.INFORMATION)
    }

    @JvmStatic
    fun warn(project: Project?, title: String, content: String) {
        notify(project, title, content, NotificationType.WARNING)
    }

    @JvmStatic
    fun error(project: Project?, title: String, content: String) {
        notify(project, title, content, NotificationType.ERROR)
    }

    @JvmStatic
    fun notifyFileExported(project: Project?, title: String, content: String, target: File) {
        runOnEdt {
            val group = NotificationGroupManager.getInstance().getNotificationGroup(GROUP_ID) ?: return@runOnEdt
            val notification = group.createNotification(title, content, NotificationType.INFORMATION)
            if (target.extension.lowercase() in setOf("pdf", "html", "md", "sql", "zip", "tar", "gz", "qp")) {
                notification.addAction(NotificationAction.createSimpleExpiring("打开文件") {
                    ApplicationManager.getApplication().executeOnPooledThread {
                        try {
                            java.awt.Desktop.getDesktop().open(target)
                        } catch (ex: Exception) {
                            warn(project, "无法打开文件", ex.message ?: target.name)
                        }
                    }
                })
            }
            notification.addAction(NotificationAction.createSimpleExpiring("复制路径") {
                CopyPasteManager.getInstance().setContents(StringSelection(target.absolutePath))
            })
            notification.addAction(
                NotificationAction.createSimpleExpiring(RevealFileAction.getActionName()) {
                    if (target.isDirectory) {
                        RevealFileAction.openDirectory(target)
                    } else if (target.exists()) {
                        RevealFileAction.openFile(target)
                    } else if (target.parentFile?.exists() == true) {
                        RevealFileAction.openDirectory(target.parentFile)
                    }
                }
            )
            notification.notify(project)
        }
    }

    fun exportFailed(project: Project?, title: String, error: Throwable, bip: Boolean = false, runLog: Boolean = false, retry: () -> Unit) {
        val detail = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
        runOnEdt {
            val group = NotificationGroupManager.getInstance().getNotificationGroup(GROUP_ID) ?: return@runOnEdt
            val message = StringUtil.escapeXmlEntities(detail.lineSequence().first().take(220))
            val notification = group.createNotification(title, message, NotificationType.ERROR)
            notification.addAction(NotificationAction.createSimpleExpiring(if (bip) "重新构建…" else "重新执行…") {
                if (project?.isDisposed != true) retry()
            })
            notification.addAction(NotificationAction.createSimpleExpiring("打开配置") {
                val settings = ShowSettingsUtil.getInstance()
                if (bip) settings.showSettingsDialog(project, BipDevConfigurable::class.java)
                else settings.showSettingsDialog(project, UapDevConfigurable::class.java)
            })
            if (bip && project != null) {
                notification.addAction(NotificationAction.createSimple("查看日志") {
                    if (project.isDisposed) return@createSimple
                    val run = com.intellij.openapi.wm.ToolWindowManager.getInstance(project)
                        .getToolWindow(com.intellij.openapi.wm.ToolWindowId.RUN)
                    if (runLog && run != null) run.activate(null)
                    else RevealFileAction.openFile(File(com.intellij.openapi.application.PathManager.getLogPath(), "idea.log"))
                })
            }
            notification.addAction(NotificationAction.createSimple("查看详情") {
                Messages.showErrorDialog(project, detail, title)
            })
            notification.notify(project)
        }
    }

    fun exportStats(start: Long, bytes: Long): String {
        val elapsed = (System.nanoTime() - start) / 1_000_000
        return "${StringUtil.formatFileSize(bytes)} · ${elapsed} ms"
    }

    @JvmStatic
    fun notifyMissingNcHome(
        project: Project?,
        message: String = "请先在「Tools -> Yon DevTools -> UAP / NCC」中配置有效的 NC Home 目录"
    ) {
        runOnEdt {
            val group = NotificationGroupManager.getInstance().getNotificationGroup(GROUP_ID) ?: return@runOnEdt
            val notification = group.createNotification("未配置 NC Home", message, NotificationType.WARNING)
            if (project != null && !project.isDisposed) {
                notification.addAction(
                    NotificationAction.createSimpleExpiring("打开 UAP / NCC 配置…") {
                        ShowSettingsUtil.getInstance().showSettingsDialog(project, UapDevConfigurable::class.java)
                    }
                )
            }
            notification.notify(project)
        }
    }

    @JvmStatic
    fun notifyMissingBipConfig(
        project: Project?,
        message: String = "请先在「Tools -> Yon DevTools -> YonBIP 旗舰版」中配置工作台地址与 AK/SK"
    ) {
        runOnEdt {
            val group = NotificationGroupManager.getInstance().getNotificationGroup(GROUP_ID) ?: return@runOnEdt
            val notification = group.createNotification("未完成 YonBIP 旗舰版配置", message, NotificationType.WARNING)
            if (project != null && !project.isDisposed) {
                notification.addAction(
                    NotificationAction.createSimpleExpiring("打开旗舰版配置…") {
                        ShowSettingsUtil.getInstance().showSettingsDialog(project, BipDevConfigurable::class.java)
                    }
                )
            }
            notification.notify(project)
        }
    }

    @JvmStatic
    fun showInlineBalloon(anchor: JComponent?, message: String, type: MessageType) {
        if (anchor == null || !anchor.isShowing) {
            return
        }
        runOnEdt {
            if (!anchor.isShowing) {
                return@runOnEdt
            }
            val escaped = StringUtil.escapeXmlEntities(message).replace("\n", "<br/>")
            JBPopupFactory.getInstance()
                .createHtmlTextBalloonBuilder(escaped, type, null)
                .setFadeoutTime(4000)
                .createBalloon()
                .show(RelativePoint.getCenterOf(anchor), Balloon.Position.above)
        }
    }

    private fun notify(project: Project?, title: String, content: String, type: NotificationType) {
        runOnEdt {
            val group = NotificationGroupManager.getInstance().getNotificationGroup(GROUP_ID) ?: return@runOnEdt
            group.createNotification(title, content, type).notify(project)
        }
    }

    private fun runOnEdt(action: () -> Unit) {
        val app = ApplicationManager.getApplication()
        if (app == null || app.isDispatchThread) {
            action()
        } else {
            app.invokeLater(action)
        }
    }
}
