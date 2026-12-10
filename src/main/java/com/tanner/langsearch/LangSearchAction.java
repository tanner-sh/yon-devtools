package com.tanner.langsearch;

import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.project.Project;
import com.tanner.abs.AbstractAnAction;
import com.tanner.logwatcher.LogWatcherToolWindowFactory;

public class LangSearchAction extends AbstractAnAction {

    @Override
    public void doAction(AnActionEvent event) {
        Project project = event.getProject();
        if (project != null && !project.isDisposed()) {
            LogWatcherToolWindowFactory.activateLangSearchTab(project);
        }
    }

}
