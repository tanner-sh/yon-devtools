package com.tanner.upm.action;

import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.tanner.abs.AbstractAnAction;
import com.tanner.base.ModuleRootUtil;
import com.tanner.base.UapProjectEnvironment;
import com.tanner.ui.UapNotifications;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.NotNull;

import java.io.File;

/**
 * 复制upm、res文件到nchome
 */
public class CopyUpmAction extends AbstractAnAction {

    @Override
    public void doAction(AnActionEvent event) {
        EjbConfCopyUtil util = new EjbConfCopyUtil();
        Project project = event.getProject();
        Module module = getSelectModule(event);
        VirtualFile selected = getSelectFile(event);
        UapProjectEnvironment environment = UapProjectEnvironment.getInstance(project);
        if (environment == null) {
            return;
        }
        String homePath = environment.getUapHomePath();
        if (StringUtils.isBlank(homePath)) {
            UapNotifications.notifyMissingNcHome(project, "请先配置 NC Home 后再复制 UPM/REST 文件");
            return;
        }
        String ncModuleName = module == null ? null : util.getNCModuleName(module);
        String sourcePath = selected == null ? null : selected.getPath();
        Task.Backgroundable task = new Task.Backgroundable(project,
                "正在复制 UPM / REST 配置到 NC Home…", true) {
            private int copied;
            private Exception failure;

            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                try {
                    copied = util.copy(homePath, ncModuleName, sourcePath, indicator);
                } catch (ProcessCanceledException exception) {
                    throw exception;
                } catch (Exception exception) {
                    failure = exception;
                }
            }

            @Override
            public void onSuccess() {
                if (failure != null) {
                    UapNotifications.error(project, "复制 UPM 文件失败",
                            StringUtils.defaultIfBlank(failure.getMessage(), "未知错误"));
                } else if (copied == 0) {
                    UapNotifications.warn(project, "未找到配置文件", "当前目录下未找到可复制的 UPM / REST 文件");
                } else {
                    UapNotifications.info(project, "UPM 配置已同步",
                            "已成功复制 " + copied + " 个 UPM / REST 文件到 NC Home");
                }
            }
        };
        ProgressManager.getInstance().run(task);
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
                flag = file.getPath().contains("META-INF") && (file.getName().endsWith(".upm")
                        || file.getName().endsWith(".rest"));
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
