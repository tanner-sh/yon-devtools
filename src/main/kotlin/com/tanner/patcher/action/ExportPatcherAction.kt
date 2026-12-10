package com.tanner.patcher.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.tanner.abs.AbstractAnAction
import com.tanner.base.YonProjectStackDetector

class ExportPatcherAction : AbstractAnAction() {

    override fun doAction(event: AnActionEvent) {
        val dialog = PatcherDialog(event)
        dialog.show()
    }

    override fun update(e: AnActionEvent) {
        val project = e.project
        val selectFileArr = getSelectFileArr(e)
        var flag = project != null && selectFileArr != null && selectFileArr.isNotEmpty()
        if (flag) {
            // Maven Web 模块仅在已配置 NC Home 或存在 UAP 模块的工程中允许走传统 UAP 补丁导出，
            // 避免误匹配 YonBIP 旗舰版 Maven 微服务工程（旗舰版应使用 YPR / QP 补丁构建）
            val allowClassicMavenWebPatch = YonProjectStackDetector.hasUapModuleOrHome(project)
            for (virtualFile in selectFileArr.orEmpty()) {
                val isUapChild = isModuleChild(virtualFile, e)
                val isClassicMavenChild = allowClassicMavenWebPatch && isMavenModuleChild(virtualFile, e)
                if (virtualFile.parent == null || !(isUapChild || isClassicMavenChild)) {
                    flag = false
                    break
                }
            }
        }
        e.presentation.isEnabledAndVisible = flag
    }
}
