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
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.NotNull;

import java.io.File;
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
        if (StringUtils.isBlank(homePath)) {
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
        } else {
            File file = new File(selectFile.getPath());
            if (file.isFile()) {
                flag = file.getName().endsWith(".xml") && file.getPath().contains("yyconfig/modules") && (
                        file.getParent().endsWith("action") || file.getParent().endsWith("authorize"));
            } else {
                flag = isModuleChild(selectFile, e);
                if (flag) {
                    Module module = getSelectModule(e);
                    VirtualFile moduleRoot = module == null ? null
                            : ModuleRootUtil.findPrimaryContentRoot(module);
                    if (moduleRoot != null) {
                        if (selectFile.getParent().equals(moduleRoot)) {
                            flag = new File(selectFile.getPath() + File.separator + "component.xml").exists();
                        }
                    }
                }
            }
        }
        e.getPresentation().setEnabledAndVisible(flag);
    }
}
