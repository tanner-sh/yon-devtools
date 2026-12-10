package com.tanner.devconfig.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.tanner.abs.AbstractAnAction
import com.tanner.script.export.dlg.ScriptExportDlg

/**
 * 导出脚本
 */
class ScriptExportAction : AbstractAnAction() {

    override fun doAction(event: AnActionEvent) {
        val dialog = ScriptExportDlg(event)
        dialog.show()
    }
}
