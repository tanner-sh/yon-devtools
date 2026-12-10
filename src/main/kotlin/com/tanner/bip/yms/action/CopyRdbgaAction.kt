package com.tanner.bip.yms.action

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.ide.CopyPasteManager
import com.tanner.bip.yms.RdbgaCodec
import com.tanner.ui.UapNotifications
import java.awt.datatransfer.StringSelection

class CopyRdbgaAction : AnAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val resolved = RdbgaCodec.resolveForProject(project)
        if (resolved.base64.isBlank()) {
            UapNotifications.warn(
                project,
                "未生成 RDBGA 路由串",
                "当前工作区与 YMS Home 下未扫描到微服务模块，也未配置外部 RDBGA 条目。"
            )
            return
        }
        CopyPasteManager.getInstance().setContents(StringSelection(resolved.base64))
        UapNotifications.info(
            project,
            "已复制 RDBGA Cookie (Base64) 到剪贴板",
            "对应明文 (${resolved.items.size} 个服务): ${resolved.plain}"
        )
    }
}
