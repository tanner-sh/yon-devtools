package com.tanner.module.action;

import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.vfs.VirtualFile;
import com.tanner.abs.AbstractAnAction;
import com.tanner.module.NewComponentDialog;
import com.tanner.ui.UapNotifications;
import org.jetbrains.annotations.NotNull;

import java.io.File;

/**
 * 新建uap组件
 */
public class CreateUapComponentAction extends AbstractAnAction {

    @Override
    public void doAction(AnActionEvent event) {
        if (!isUapMoudle(event)) {
            UapNotifications.warn(event.getProject(), "请选择 UAP 模块根目录",
                    "需在包含 META-INF/module.xml 的模块根目录下创建 UAP 组件");
            return;
        }
        NewComponentDialog dialog = new NewComponentDialog(event);
        dialog.show();
    }

    @Override
    public void update(@NotNull AnActionEvent e) {
        VirtualFile file = getSelectFile(e);
        Module module = getSelectModule(e);
        boolean flag =
                file != null && module != null && module.getName().equals(file.getName()) && new File(
                        file.getPath() + File.separator + "META-INF" + File.separator + "module.xml").exists();
        e.getPresentation().setEnabledAndVisible(flag);
    }

}
