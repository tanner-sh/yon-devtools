package com.tanner.library.action;

import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.LangDataKeys;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.tanner.abs.AbstractAnAction;
import com.tanner.base.BusinessException;
import com.tanner.base.ProjectManager;
import com.tanner.ui.UapBackgroundTasks;
import com.tanner.ui.UapNotifications;
import org.jetbrains.annotations.NotNull;

/**
 * 异步绑定模块 UAP 类路径
 */
public class LibrariesSetAction extends AbstractAnAction {

    @Override
    public void doAction(AnActionEvent event) {
        Project project = event.getProject();
        if (project == null || !isUapMoudle(event)) {
            return;
        }
        Module module = event.getData(LangDataKeys.MODULE);
        if (module == null) {
            return;
        }
        String moduleName = " (" + module.getName() + ")";
        UapBackgroundTasks.run(
                project,
                "正在同步模块 UAP 类路径" + moduleName + "…",
                true,
                null,
                null,
                null,
                indicator -> {
                    indicator.setIndeterminate(true);
                    try {
                        ProjectManager.getInstance(project).setModuleLibrary(project, module);
                        return true;
                    } catch (BusinessException e) {
                        throw new IllegalStateException(e.getMessage(), e);
                    }
                },
                ignored -> {
                    UapNotifications.info(project, "UAP 类路径已配置", "已更新模块依赖库" + moduleName);
                    return kotlin.Unit.INSTANCE;
                },
                null,
                null,
                "设置 UAP 类路径失败"
        );
    }

    @Override
    public void update(@NotNull AnActionEvent e) {
        VirtualFile file = getSelectFile(e);
        boolean flag = isModuleChild(file, e);
        e.getPresentation().setEnabledAndVisible(flag);
    }
}
