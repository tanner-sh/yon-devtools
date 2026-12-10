package com.tanner.logwatcher;

import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import org.jetbrains.annotations.NotNull;

public class LogWatcherToolWindowFactory implements ToolWindowFactory, DumbAware {

    public static final String TOOL_WINDOW_ID = UapToolWindowContentBuilder.TOOL_WINDOW_ID;

    public static void activateLangSearchTab(Project project) {
        UapToolWindowContentBuilder.activateLangSearchTab(project);
    }

    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        UapToolWindowContentBuilder.populate(project, toolWindow);
    }
}
