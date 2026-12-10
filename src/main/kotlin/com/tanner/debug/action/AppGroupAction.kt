package com.tanner.debug.action

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.LangDataKeys
import com.intellij.openapi.project.DumbAware
import com.tanner.base.ModuleRootUtil

class AppGroupAction : DefaultActionGroup(), DumbAware {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        val module = e.getData(LangDataKeys.MODULE)
        val moduleRoot = if (module == null) null else ModuleRootUtil.findPrimaryContentRoot(module)
        val flag = module != null
                && file != null
                && file.isDirectory
                && file.parent != null
                && module.name == file.name
                && moduleRoot != null
                && moduleRoot.findFileByRelativePath("META-INF/module.xml") != null
        e.presentation.isEnabledAndVisible = flag
    }
}
