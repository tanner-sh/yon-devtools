package com.tanner.library.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.LangDataKeys
import com.tanner.abs.AbstractAnAction
import com.tanner.base.BusinessException
import com.tanner.base.ProjectManager
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications

/**
 * 异步绑定模块 UAP 类路径
 */
class LibrariesSetAction : AbstractAnAction() {

    override fun doAction(event: AnActionEvent) {
        val project = event.project
        if (project == null || !isUapMoudle(event)) {
            return
        }
        val module = event.getData(LangDataKeys.MODULE) ?: return
        val moduleName = " (" + module.name + ")"
        UapBackgroundTasks.run(
            project = project,
            title = "正在同步模块 UAP 类路径$moduleName…",
            cancellable = true,
            backgroundWork = { indicator ->
                indicator.isIndeterminate = true
                try {
                    ProjectManager.getInstance(project).setModuleLibrary(project, module)
                    true
                } catch (e: BusinessException) {
                    throw IllegalStateException(e.message, e)
                }
            },
            onSuccess = {
                UapNotifications.info(project, "UAP 类路径已配置", "已更新模块依赖库$moduleName")
            },
            errorNotificationTitle = "设置 UAP 类路径失败"
        )
    }

    override fun update(e: AnActionEvent) {
        val file = getSelectFile(e)
        val flag = isModuleChild(file, e)
        e.presentation.isEnabledAndVisible = flag
    }
}
