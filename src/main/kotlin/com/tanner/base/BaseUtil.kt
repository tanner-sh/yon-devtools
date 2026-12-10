package com.tanner.base;

import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.LangDataKeys;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;

public final class BaseUtil {

    private BaseUtil() {
    }

    @NotNull
    public static Project getProject(@NotNull AnActionEvent event) throws BusinessException {
        Project project = event.getProject();
        if (project == null || project.isDisposed()) {
            throw new BusinessException("无法获取当前项目");
        }
        return project;
    }

    @NotNull
    public static Module getModule(@NotNull AnActionEvent event) throws BusinessException {
        Module module = event.getData(LangDataKeys.MODULE);
        if (module == null || module.isDisposed()) {
            throw new BusinessException("请选择模块");
        }
        return module;
    }
}
