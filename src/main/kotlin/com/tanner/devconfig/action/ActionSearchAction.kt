package com.tanner.devconfig.action;

import com.intellij.ide.actions.searcheverywhere.SearchEverywhereManager;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.tanner.actionsearch.UapActionSearchEverywhereContributor;
import com.tanner.base.UapProjectEnvironment;
import com.tanner.ui.UapNotifications;
import com.intellij.openapi.util.text.StringUtil;
import org.jetbrains.annotations.NotNull;

public class ActionSearchAction extends AnAction implements DumbAware {

    @Override
    public @NotNull ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.BGT;
    }

    @Override
    public void actionPerformed(@NotNull AnActionEvent e) {
        Project project = e.getProject();
        if (project == null) {
            return;
        }
        UapProjectEnvironment environment = UapProjectEnvironment.getInstance(project);
        if (environment == null || StringUtil.isEmptyOrSpaces(environment.getUapHomePath())) {
            UapNotifications.notifyMissingNcHome(project, "请先配置 NC Home 后再检索 NCC Action");
            return;
        }
        SearchEverywhereManager.getInstance(project)
                .show(UapActionSearchEverywhereContributor.CONTRIBUTOR_ID, "", e);
    }

}
