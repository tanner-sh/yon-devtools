package com.tanner.ui

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.ui.TitledSeparator
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Reusable native checkable JBTable component with built-in select-all/unselect-all icon toolbar,
 * TableSpeedSearch, BulkTableModel batch updates, and checked-count listeners.
 */
class CheckableTablePanel(
    val model: BulkTableModel,
    private val checkColumnIndex: Int = 1,
    emptyText: String,
    vararg columnWidths: Int,
    leadingActions: List<AnAction> = emptyList(),
    trailingActions: List<AnAction> = emptyList()
) {

    val table: JBTable = JBTable(model)
    val scrollPane: JBScrollPane = JBScrollPane(table)
    val toolbarComponent: JComponent

    private val checkListeners = mutableListOf<(checkedCount: Int, totalCount: Int) -> Unit>()

    init {
        TableUiSupport.configureNativeTable(table, emptyText, *columnWidths)

        val allActions = buildList {
            addAll(leadingActions)
            add(TableUiSupport.selectAllAction { setAllChecked(true) })
            add(TableUiSupport.unselectAllAction { setAllChecked(false) })
            addAll(trailingActions)
        }.toTypedArray()

        toolbarComponent = TableUiSupport.createInlineActionToolbar(table, *allActions)

        model.addTableModelListener {
            val total = model.rowCount
            val checked = countChecked()
            checkListeners.forEach { listener -> listener(checked, total) }
        }
    }

    fun createTitledCard(title: String): JPanel {
        return JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            border = JBUI.Borders.empty(0, 4)
            val header = JPanel(BorderLayout()).apply {
                add(TitledSeparator(title), BorderLayout.CENTER)
                add(toolbarComponent, BorderLayout.EAST)
            }
            add(header, BorderLayout.NORTH)
            add(scrollPane, BorderLayout.CENTER)
        }
    }

    fun setAllChecked(checked: Boolean) {
        model.setBooleanColumn(checkColumnIndex, checked)
    }

    fun replaceRows(rows: List<Array<Any?>>) {
        model.replaceRows(rows)
    }

    fun clearRows() {
        model.clearRows()
    }

    fun setBusy(busy: Boolean) {
        table.setPaintBusy(busy)
    }

    fun totalCount(): Int = model.rowCount

    fun countChecked(): Int {
        var count = 0
        for (row in 0 until model.rowCount) {
            if (model.getValueAt(row, checkColumnIndex) == true) {
                count++
            }
        }
        return count
    }

    fun addCheckStateListener(listener: (checkedCount: Int, totalCount: Int) -> Unit) {
        checkListeners.add(listener)
    }
}
