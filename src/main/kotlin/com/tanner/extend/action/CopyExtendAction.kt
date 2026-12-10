package com.tanner.extend.action;

import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.tanner.abs.AbstractAnAction;
import com.tanner.base.ModuleRootUtil;
import com.tanner.base.UapProjectEnvironment;
import com.tanner.ui.UapBackgroundTasks;
import com.tanner.ui.UapNotifications;
import com.intellij.openapi.util.text.StringUtil;
import org.jetbrains.annotations.NotNull;

import java.nio.file.Path;

public class CopyExtendAction extends AbstractAnAction {

    @Override
    public void doAction(AnActionEvent event) {
        Project project = event.getProject();
        VirtualFile selected = getSelectFile(event);
        UapProjectEnvironment environment = UapProjectEnvironment.getInstance(project);
        if (environment == null) {
            return;
        }
        String homePath = environment.getUapHomePath();
        if (StringUtil.isEmptyOrSpaces(homePath)) {
            UapNotifications.notifyMissingNcHome(project, "请先配置 NC Home 后再复制鉴权文件");
            return;
        }
        Path source = selected == null ? null : Path.of(selected.getPath());
        UapBackgroundTasks.run(
                project,
                "正在复制鉴权文件到 NC Home…",
                true,
                null,
                null,
                null,
                indicator -> {
                    try {
                        return ExtendCopyUtil.copyToNCHome(homePath, source, indicator);
                    } catch (RuntimeException e) {
                        throw e;
                    } catch (Exception e) {
                        throw new IllegalStateException(e.getMessage(), e);
                    }
                },
                copied -> {
                    if (copied == 0) {
                        UapNotifications.warn(project, "未找到鉴权文件", "当前目录下未找到可复制的鉴权 XML 文件");
                    } else {
                        UapNotifications.info(project, "鉴权文件已同步",
                                "已成功复制 " + copied + " 个鉴权配置文件到 NC Home");
                    }
                    return kotlin.Unit.INSTANCE;
                },
                null,
                null,
                "复制鉴权文件失败"
        );
    }

    @Override
    public void update(@NotNull AnActionEvent e) {
        VirtualFile selectFile = getSelectFile(e);
        boolean flag;
        if (selectFile == null || selectFile.getParent() == null) {
            flag = false;
        } else if (!selectFile.isDirectory()) {
            String parentName = selectFile.getParent().getName();
            flag = selectFile.getName().endsWith(".xml")
                    && selectFile.getPath().contains("yyconfig/modules")
                    && ("action".equals(parentName) || "authorize".equals(parentName));
        } else {
            flag = isModuleChild(selectFile, e);
            if (flag) {
                Module module = getSelectModule(e);
                VirtualFile moduleRoot = module == null ? null
                        : ModuleRootUtil.findPrimaryContentRoot(module);
                if (moduleRoot != null && selectFile.getParent().equals(moduleRoot)) {
                    flag = selectFile.findChild("component.xml") != null;
                }
            }
        }
        e.getPresentation().setEnabledAndVisible(flag);
    }
}
