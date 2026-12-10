package com.tanner.module.action;

import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.tanner.abs.AbstractAnAction;
import com.tanner.base.BusinessException;
import com.tanner.module.util.ModuleUtil;
import com.tanner.ui.UapNotifications;
import org.jetbrains.annotations.NotNull;

import java.io.File;

/**
 * 转化为uap模块
 */
public class ConvertToUapModuleAction extends AbstractAnAction {

    @Override
    public void doAction(AnActionEvent event) {
        Project project = event.getProject();
        VirtualFile[] files = getSelectFileArr(event);
        if (files == null || files.length == 0) {
            return;
        }
        ModuleUtil util = new ModuleUtil();
        int converted = 0;
        for (VirtualFile f : files) {
            try {
                util.coverToModule(project, f.getPath());
                converted++;
            } catch (BusinessException businessException) {
                UapNotifications.error(project, "转换 UAP 模块失败", businessException.getMessage());
                return;
            }
        }
        UapNotifications.info(project, "已转为 UAP 模块", "成功转换 " + converted + " 个模块并绑定 UAP 类路径");
    }

    @Override
    public void update(@NotNull AnActionEvent e) {
        boolean flag = true;
        VirtualFile[] selectFileArr = getSelectFileArr(e);
        if (selectFileArr == null || selectFileArr.length == 0) {
            flag = false;
        } else {
            for (VirtualFile virtualFile : selectFileArr) {
                if (virtualFile.getParent() == null) {
                    flag = false;
                    break;
                }
                Module module = com.intellij.openapi.module.ModuleUtil.findModuleForFile(virtualFile,
                        e.getProject());
                //这里当前目录如果没有转module，会找到上曾module，所以永远不是空
                boolean valid = module != null && !module.getName().equals(virtualFile.getName()) && new File(
                        virtualFile.getPath() + File.separator + "META-INF" + File.separator
                                + "module.xml").exists();
                if (!valid) {
                    flag = false;
                    break;
                }
            }
        }
        e.getPresentation().setEnabledAndVisible(flag);
    }
}
