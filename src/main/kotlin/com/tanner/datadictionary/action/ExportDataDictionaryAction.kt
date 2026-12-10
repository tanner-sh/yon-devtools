package com.tanner.datadictionary.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.tanner.abs.AbstractAnAction

class ExportDataDictionaryAction : AbstractAnAction() {

    override fun doAction(event: AnActionEvent) {
        val dialog = DataDictionaryExportDlg(event.project)
        dialog.show()
    }

}
