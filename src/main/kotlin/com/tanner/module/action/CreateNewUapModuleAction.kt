package com.tanner.module.action;

import com.intellij.openapi.actionSystem.ActionPlaces;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.project.Project;
import com.tanner.abs.AbstractAnAction;
import com.tanner.base.YonProjectStackDetector;
import com.tanner.module.NewModuleDialog;
import org.jetbrains.annotations.NotNull;

/**
 * 新建 UAP 业务模块
 */
public class CreateNewUapModuleAction extends AbstractAnAction {

    @Override
    public void doAction(AnActionEvent event) {
        NewModuleDialog dialog = new NewModuleDialog(event);
        dialog.show();
    }

    @Override
    public void update(@NotNull AnActionEvent e) {
        Project project = e.getProject();
        if (project == null || project.isDisposed()) {
            e.getPresentation().setEnabledAndVisible(false);
            return;
        }
        // 在纯 YonBIP 旗舰版工程的右键弹出 New 菜单中自动隐藏传统 UAP 模块创建项，避免跨栈混淆
        if (!ActionPlaces.MAIN_MENU.equals(e.getPlace())
                && YonProjectStackDetector.detectStack(project)
                == YonProjectStackDetector.ProjectStack.YONBIP_FLAGSHIP) {
            e.getPresentation().setEnabledAndVisible(false);
            return;
        }
        e.getPresentation().setEnabledAndVisible(true);
    }

}
