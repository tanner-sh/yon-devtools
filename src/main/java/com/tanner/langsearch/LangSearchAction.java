package com.tanner.langsearch;

import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindowManager;
import com.tanner.abs.AbstractAnAction;
import com.tanner.logwatcher.LogWatcherToolWindowFactory;

public class LangSearchAction extends AbstractAnAction {

    @Override
    public void doAction(AnActionEvent event) {
        Project project = event.getProject();
        if (project != null && ToolWindowManager.getInstance(project)
                .getToolWindow(LogWatcherToolWindowFactory.TOOL_WINDOW_ID) != null) {
            LogWatcherToolWindowFactory.activateLangSearchTab(project);
        } else {
            new LangSearchDlg(event).show();
        }
    }

}
