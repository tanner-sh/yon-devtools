package com.tanner.devconfig.action;

import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.options.ShowSettingsUtil;
import com.intellij.openapi.project.Project;
import com.tanner.abs.AbstractAnAction;
import com.tanner.devconfig.DevConfigDialog;
import com.tanner.devconfig.UapDevConfigurable;

/**
 * 集成环境配置按钮（直接打开 IDE 原生 Settings -> Tools -> Yon DevTools）
 */
public class DevConfigAction extends AbstractAnAction {

    @Override
    public void doAction(AnActionEvent event) {
        Project project = event.getProject();
        if (project != null && !project.isDisposed()) {
            ShowSettingsUtil.getInstance().showSettingsDialog(project, UapDevConfigurable.class);
        } else {
            new DevConfigDialog(null).show();
        }
    }
}
