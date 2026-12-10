package com.tanner.devconfig.action;

import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.project.Project;
import com.tanner.abs.AbstractAnAction;
import com.tanner.base.UapProjectEnvironment;
import com.tanner.ui.UapNotifications;
import org.apache.commons.lang3.StringUtils;

import java.io.File;

/**
 * 运行sysConfig
 */
public class RunSysConfigAction extends AbstractAnAction {

    @Override
    public void doAction(AnActionEvent event) {
        Project project = event.getProject();
        UapProjectEnvironment environment = UapProjectEnvironment.getInstance(project);
        String ncHomePath = environment == null ? null : environment.getUapHomePath();
        if (StringUtils.isBlank(ncHomePath)) {
            UapNotifications.notifyMissingNcHome(project, "请先配置 NC Home 目录后再启动 sysConfig");
            return;
        }
        File homeDir = new File(ncHomePath);
        if (!homeDir.exists()) {
            UapNotifications.notifyMissingNcHome(project, "当前配置的 NC Home 目录不存在：" + ncHomePath);
            return;
        }
        String osName = System.getProperty("os.name", "");
        try {
            File script;
            ProcessBuilder processBuilder;
            if (osName.startsWith("Windows")) {
                script = new File(ncHomePath, "bin" + File.separator + "sysConfig.bat");
                processBuilder = new ProcessBuilder("cmd.exe", "/c", script.getAbsolutePath());
            } else if (osName.startsWith("Mac") || osName.startsWith("Linux")) {
                script = new File(ncHomePath, "bin" + File.separator + "sysConfig.sh");
                processBuilder = new ProcessBuilder("sh", script.getAbsolutePath());
            } else {
                UapNotifications.warn(project, "不支持的操作系统", "暂不支持在 " + osName + " 上直接运行 sysConfig");
                return;
            }
            if (!script.isFile()) {
                UapNotifications.error(project, "未找到 sysConfig 脚本", script.getAbsolutePath());
                return;
            }
            processBuilder.directory(homeDir).start();
            UapNotifications.info(project, "已启动 sysConfig", script.getName());
        } catch (Exception e) {
            UapNotifications.error(project, "启动 sysConfig 失败",
                    StringUtils.defaultIfBlank(e.getMessage(), e.getClass().getSimpleName()));
        }
    }

}
