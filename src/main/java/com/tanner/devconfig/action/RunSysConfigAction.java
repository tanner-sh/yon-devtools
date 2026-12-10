package com.tanner.devconfig.action;

import com.intellij.execution.configurations.GeneralCommandLine;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.SystemInfo;
import com.intellij.openapi.util.text.StringUtil;
import com.tanner.abs.AbstractAnAction;
import com.tanner.base.UapProjectEnvironment;
import com.tanner.ui.UapNotifications;

import java.io.File;

/**
 * 运行 NC Home 下的 sysConfig 工具
 */
public class RunSysConfigAction extends AbstractAnAction {

    @Override
    public void doAction(AnActionEvent event) {
        Project project = event.getProject();
        UapProjectEnvironment environment = UapProjectEnvironment.getInstance(project);
        String ncHomePath = environment == null ? null : environment.getUapHomePath();
        if (StringUtil.isEmptyOrSpaces(ncHomePath)) {
            UapNotifications.notifyMissingNcHome(project, "请先配置 NC Home 目录后再启动 sysConfig");
            return;
        }
        File homeDir = new File(ncHomePath);
        if (!homeDir.isDirectory()) {
            UapNotifications.notifyMissingNcHome(project, "当前配置的 NC Home 目录不存在：" + ncHomePath);
            return;
        }
        try {
            File script;
            GeneralCommandLine commandLine;
            if (SystemInfo.isWindows) {
                script = new File(homeDir, "bin" + File.separator + "sysConfig.bat");
                commandLine = new GeneralCommandLine("cmd.exe", "/c", script.getAbsolutePath());
            } else if (SystemInfo.isMac || SystemInfo.isLinux) {
                script = new File(homeDir, "bin" + File.separator + "sysConfig.sh");
                commandLine = new GeneralCommandLine("sh", script.getAbsolutePath());
            } else {
                UapNotifications.warn(project, "不支持的操作系统", "暂不支持在 " + SystemInfo.OS_NAME + " 上直接运行 sysConfig");
                return;
            }
            if (!script.isFile()) {
                UapNotifications.error(project, "未找到 sysConfig 脚本", script.getAbsolutePath());
                return;
            }
            commandLine.withWorkDirectory(homeDir).createProcess();
            UapNotifications.info(project, "已启动 sysConfig", script.getName());
        } catch (Exception e) {
            UapNotifications.error(project, "启动 sysConfig 失败",
                    StringUtil.isEmptyOrSpaces(e.getMessage()) ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

}
