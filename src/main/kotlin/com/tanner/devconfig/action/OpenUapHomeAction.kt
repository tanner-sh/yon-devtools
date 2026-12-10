package com.tanner.devconfig.action;

import com.intellij.ide.actions.RevealFileAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.project.Project;
import com.tanner.abs.AbstractAnAction;
import com.tanner.base.UapProjectEnvironment;
import com.intellij.openapi.util.text.StringUtil;
import com.tanner.ui.UapNotifications;

import java.io.File;

/**
 * 打开uap目录
 */
public class OpenUapHomeAction extends AbstractAnAction {

    @Override
    public void doAction(AnActionEvent event) {
        Project project = event.getProject();
        UapProjectEnvironment environment = UapProjectEnvironment.getInstance(project);
        String ncHomePath = environment == null ? null : environment.getUapHomePath();
        if (StringUtil.isEmptyOrSpaces(ncHomePath)) {
            UapNotifications.notifyMissingNcHome(project, "请先配置 NC Home 目录后再打开");
            return;
        }
        File homeDir = new File(ncHomePath);
        if (!homeDir.exists()) {
            UapNotifications.notifyMissingNcHome(project, "当前配置的 NC Home 目录不存在：" + ncHomePath);
            return;
        }
        RevealFileAction.openDirectory(homeDir);
    }
}
