package com.tanner.abs

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.LangDataKeys
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.vfs.VirtualFile
import com.tanner.base.ModuleRootUtil

/**
 * IDEA Action 抽象基类（默认后台线程 BGT 更新状态，全部基于内存 VFS 检查，支持索引期 DumbAware）
 */
abstract class AbstractAnAction : AnAction(), DumbAware {

    override fun getActionUpdateThread(): ActionUpdateThread {
        return ActionUpdateThread.BGT
    }

    override fun actionPerformed(anActionEvent: AnActionEvent) {
        doAction(anActionEvent)
    }

    abstract fun doAction(event: AnActionEvent)

    fun getSelectFile(event: AnActionEvent): VirtualFile? {
        return event.getData(CommonDataKeys.VIRTUAL_FILE)
    }

    fun getSelectFileArr(event: AnActionEvent): Array<VirtualFile>? {
        return event.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)
    }

    /**
     * 是否 UAP/NC 模块根目录（纯 VFS 判断，零磁盘阻塞 I/O）
     */
    fun isUapMoudle(event: AnActionEvent): Boolean {
        val selectFile = getSelectFile(event)
        if (selectFile == null || !selectFile.isDirectory) {
            return false
        }
        val project = event.project
        if (project == null || project.isDisposed) {
            return false
        }
        val module = ModuleUtil.findModuleForFile(selectFile, project) ?: return false
        return module.name == selectFile.name
                && selectFile.findFileByRelativePath("META-INF/module.xml") != null
    }

    fun isModuleChild(file: VirtualFile?, event: AnActionEvent): Boolean {
        if (file == null) {
            return false
        }
        val project = event.project
        if (project == null || project.isDisposed) {
            return false
        }
        val module = ModuleUtil.findModuleForFile(file, project) ?: return false
        val moduleRoot = ModuleRootUtil.findPrimaryContentRoot(module)
        return moduleRoot != null
                && moduleRoot.findFileByRelativePath("META-INF/module.xml") != null
    }

    fun isMavenModuleChild(file: VirtualFile?, event: AnActionEvent): Boolean {
        if (file == null) {
            return false
        }
        val project = event.project
        if (project == null || project.isDisposed) {
            return false
        }
        val module = ModuleUtil.findModuleForFile(file, project) ?: return false
        val moduleRoot = ModuleRootUtil.findPrimaryContentRoot(module)
        return moduleRoot != null && moduleRoot.findChild("pom.xml") != null
    }

    fun getSelectModule(event: AnActionEvent): Module? {
        return event.getData(LangDataKeys.MODULE)
    }
}
