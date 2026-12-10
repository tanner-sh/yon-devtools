package com.tanner.abs;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.actionSystem.LangDataKeys;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleUtil;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.tanner.base.ModuleRootUtil;
import org.jetbrains.annotations.NotNull;

/**
 * IDEA Action 抽象基类（默认后台线程 BGT 更新状态，全部基于内存 VFS 检查，支持索引期 DumbAware）
 */
public abstract class AbstractAnAction extends AnAction implements DumbAware {

    @Override
    public @NotNull ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.BGT;
    }

    @Override
    public void actionPerformed(@NotNull AnActionEvent anActionEvent) {
        doAction(anActionEvent);
    }

    public abstract void doAction(AnActionEvent event);

    public VirtualFile getSelectFile(AnActionEvent event) {
        return event.getData(CommonDataKeys.VIRTUAL_FILE);
    }

    public VirtualFile[] getSelectFileArr(AnActionEvent event) {
        return event.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY);
    }

    /**
     * 是否 UAP/NC 模块根目录（纯 VFS 判断，零磁盘阻塞 I/O）
     */
    public boolean isUapMoudle(@NotNull AnActionEvent event) {
        VirtualFile selectFile = getSelectFile(event);
        if (selectFile == null || !selectFile.isDirectory()) {
            return false;
        }
        Project project = event.getProject();
        if (project == null || project.isDisposed()) {
            return false;
        }
        Module module = ModuleUtil.findModuleForFile(selectFile, project);
        if (module == null) {
            return false;
        }
        return module.getName().equals(selectFile.getName())
                && selectFile.findFileByRelativePath("META-INF/module.xml") != null;
    }

    public boolean isModuleChild(VirtualFile file, AnActionEvent event) {
        if (file == null) {
            return false;
        }
        Project project = event.getProject();
        if (project == null || project.isDisposed()) {
            return false;
        }
        Module module = ModuleUtil.findModuleForFile(file, project);
        if (module == null) {
            return false;
        }
        VirtualFile moduleRoot = ModuleRootUtil.findPrimaryContentRoot(module);
        return moduleRoot != null
                && moduleRoot.findFileByRelativePath("META-INF/module.xml") != null;
    }

    public boolean isMavenModuleChild(VirtualFile file, AnActionEvent event) {
        if (file == null) {
            return false;
        }
        Project project = event.getProject();
        if (project == null || project.isDisposed()) {
            return false;
        }
        Module module = ModuleUtil.findModuleForFile(file, project);
        if (module == null) {
            return false;
        }
        VirtualFile moduleRoot = ModuleRootUtil.findPrimaryContentRoot(module);
        return moduleRoot != null && moduleRoot.findChild("pom.xml") != null;
    }

    public Module getSelectModule(AnActionEvent event) {
        return event.getData(LangDataKeys.MODULE);
    }
}
