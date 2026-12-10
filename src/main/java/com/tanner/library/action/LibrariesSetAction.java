package com.tanner.library.action;

import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.LangDataKeys;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.tanner.abs.AbstractAnAction;
import com.tanner.base.BusinessException;
import com.tanner.base.ProjectManager;
import com.tanner.ui.UapNotifications;
import org.jetbrains.annotations.NotNull;

/**
 * 设置模块类路径
 */
public class LibrariesSetAction extends AbstractAnAction {

    @Override
    public void doAction(AnActionEvent event) {
        Project project = event.getProject();
        try {
            if (isUapMoudle(event)) {
                Module module = event.getData(LangDataKeys.MODULE);
                ProjectManager.getInstance().setModuleLibrary(project, module);
                String moduleName = module == null ? "" : " (" + module.getName() + ")";
                UapNotifications.info(project, "UAP 类路径已配置", "已更新模块依赖库" + moduleName);
            }
        } catch (BusinessException e) {
            UapNotifications.error(project, "设置 UAP 类路径失败", e.getMessage());
        }
    }

    @Override
    public void update(@NotNull AnActionEvent e) {
        VirtualFile file = getSelectFile(e);
        boolean flag = isModuleChild(file, e);
        e.getPresentation().setEnabledAndVisible(flag);
    }
}
