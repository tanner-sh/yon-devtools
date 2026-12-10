package com.tanner.module.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.vfs.VirtualFile
import com.tanner.abs.AbstractAnAction
import com.tanner.base.BusinessException
import com.tanner.module.util.ModuleUtil
import com.tanner.ui.UapNotifications

/**
 * 转化为uap模块
 */
class ConvertToUapModuleAction : AbstractAnAction() {

    override fun doAction(event: AnActionEvent) {
        val project = event.project ?: return
        val files: Array<VirtualFile>? = getSelectFileArr(event)
        if (files == null || files.isEmpty()) {
            return
        }
        val util = ModuleUtil()
        var converted = 0
        for (f in files) {
            try {
                util.coverToModule(project, f.path)
                converted++
            } catch (businessException: BusinessException) {
                UapNotifications.error(project, "转换 UAP 模块失败", businessException.message.orEmpty())
                return
            }
        }
        UapNotifications.info(project, "已转为 UAP 模块", "成功转换 $converted 个模块并绑定 UAP 类路径")
    }

    override fun update(e: AnActionEvent) {
        var flag = true
        val selectFileArr: Array<VirtualFile>? = getSelectFileArr(e)
        if (selectFileArr == null || selectFileArr.isEmpty()) {
            flag = false
        } else {
            val project = e.project
            for (virtualFile in selectFileArr) {
                if (virtualFile.parent == null) {
                    flag = false
                    break
                }
                val module = project?.let {
                    com.intellij.openapi.module.ModuleUtil.findModuleForFile(virtualFile, it)
                }
                //这里当前目录如果没有转module，会找到上曾module，所以永远不是空
                val valid = virtualFile.isDirectory
                        && module != null
                        && module.name != virtualFile.name
                        && virtualFile.findFileByRelativePath("META-INF/module.xml") != null
                if (!valid) {
                    flag = false
                    break
                }
            }
        }
        e.presentation.isEnabledAndVisible = flag
    }
}
