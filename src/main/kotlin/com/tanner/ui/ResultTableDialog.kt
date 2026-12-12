package com.tanner.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JComponent

internal class ResultTableDialog(
    project: Project?, caption: String, columns: Array<String>, rows: List<Array<Any?>>,
    private val locate: ((Int) -> Unit)? = null
) : DialogWrapper(project) {
    private val table = JBTable(BulkTableModel(columns, Array(columns.size) { String::class.java }, emptySet())
        .apply { replaceRows(rows) }).apply {
        autoCreateRowSorter = true
        if (rowCount > 0) setRowSelectionInterval(0, 0)
        emptyText.text = "没有可显示的记录"
        cellSelectionEnabled = true
    }

    init {
        title = caption
        init()
        setOKButtonText(if (locate == null) "关闭" else "导出…")
        isOKActionEnabled = locate == null || rows.isNotEmpty()
    }

    override fun createCenterPanel(): JComponent = JBScrollPane(table).apply {
        preferredSize = JBUI.size(890, 420)
    }

    override fun createActions(): Array<Action> {
        val open = locate ?: return arrayOf(okAction)
        return arrayOf(object : AbstractAction("定位文件") {
            override fun actionPerformed(e: ActionEvent) {
                if (table.selectedRow >= 0) open(table.convertRowIndexToModel(table.selectedRow))
            }
        }, object : AbstractAction("重新检查") {
            override fun actionPerformed(e: ActionEvent) = close(RECHECK)
        }, okAction, cancelAction)
    }

    companion object {
        const val RECHECK = 12
    }
}
