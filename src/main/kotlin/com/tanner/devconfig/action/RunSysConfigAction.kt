package com.tanner.devconfig.action

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.text.StringUtil
import com.tanner.abs.AbstractAnAction
import com.tanner.base.UapProjectEnvironment
import com.tanner.ui.UapNotifications
import java.io.File

/**
 * 运行 NC Home 下的 sysConfig 工具
 */
class RunSysConfigAction : AbstractAnAction() {

    override fun doAction(event: AnActionEvent) {
        val project = event.project
        val environment: UapProjectEnvironment? = UapProjectEnvironment.getInstance(project)
        val ncHomePath: String? = environment?.uapHomePath
        if (ncHomePath == null || StringUtil.isEmptyOrSpaces(ncHomePath)) {
            UapNotifications.notifyMissingNcHome(project, "请先配置 NC Home 目录后再启动 sysConfig")
            return
        }
        val homeDir = File(ncHomePath)
        if (!homeDir.isDirectory) {
            UapNotifications.notifyMissingNcHome(project, "当前配置的 NC Home 目录不存在：$ncHomePath")
            return
        }
        try {
            val script: File
            val commandLine: GeneralCommandLine
            if (SystemInfo.isWindows) {
                script = File(homeDir, "bin" + File.separator + "sysConfig.bat")
                commandLine = GeneralCommandLine("cmd.exe", "/c", script.absolutePath)
            } else if (SystemInfo.isMac || SystemInfo.isLinux) {
                script = File(homeDir, "bin" + File.separator + "sysConfig.sh")
                commandLine = GeneralCommandLine("sh", script.absolutePath)
            } else {
                UapNotifications.warn(project, "不支持的操作系统", "暂不支持在 " + SystemInfo.OS_NAME + " 上直接运行 sysConfig")
                return
            }
            if (!script.isFile) {
                UapNotifications.error(project, "未找到 sysConfig 脚本", script.absolutePath)
                return
            }
            commandLine.withWorkDirectory(homeDir).createProcess()
            UapNotifications.info(project, "已启动 sysConfig", script.name)
        } catch (e: Exception) {
            val message = e.message
            UapNotifications.error(
                project, "启动 sysConfig 失败",
                if (message == null || StringUtil.isEmptyOrSpaces(message)) e.javaClass.simpleName else message
            )
        }
    }

}
