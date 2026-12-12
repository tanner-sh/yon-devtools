package com.tanner.ui

import javax.swing.table.AbstractTableModel

/**
 * A table model that replaces or updates rows with a single Swing model event.
 */
open class BulkTableModel(
    columnNames: Array<String>,
    columnClasses: Array<Class<*>>,
    editableColumns: Set<Int>
) : AbstractTableModel() {

    private val columnNames: Array<String> = columnNames.clone()
    private val columnClasses: Array<Class<*>> = columnClasses.clone()
    private val editableColumns: Set<Int> = java.util.Set.copyOf(editableColumns)
    private val rows: MutableList<Array<Any?>> = ArrayList()

    // Only compute columns used as checkboxes. A row replacement resets their counts.
    private val checkedCounts = IntArray(columnNames.size) { -1 }

    fun countChecked(column: Int): Int {
        if (checkedCounts[column] < 0) checkedCounts[column] = rows.count { it[column] == true }
        return checkedCounts[column]
    }

    override fun getRowCount(): Int {
        return rows.size
    }

    override fun getColumnCount(): Int {
        return columnNames.size
    }

    override fun getColumnName(column: Int): String {
        return columnNames[column]
    }

    override fun getColumnClass(columnIndex: Int): Class<*> {
        return columnClasses[columnIndex]
    }

    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any? {
        return rows[rowIndex][columnIndex]
    }

    override fun setValueAt(value: Any?, row: Int, column: Int) {
        if (checkedCounts[column] >= 0) {
            if (rows[row][column] == true) checkedCounts[column]--
            if (value == true) checkedCounts[column]++
        }
        rows[row][column] = value
        fireTableCellUpdated(row, column)
    }

    override fun isCellEditable(row: Int, column: Int): Boolean {
        return editableColumns.contains(column)
    }

    fun replaceRows(rows: List<Array<Any?>>) {
        checkedCounts.fill(-1)
        this.rows.clear()
        for (row in rows) {
            this.rows.add(row.clone())
        }
        fireTableDataChanged()
    }

    fun clearRows() {
        if (rows.isEmpty()) {
            return
        }
        rows.clear()
        checkedCounts.fill(0)
        fireTableDataChanged()
    }

    fun updateChecks(column: Int, selection: (Int, Boolean) -> Boolean) {
        var count = 0
        rows.forEachIndexed { index, row ->
            val checked = selection(index, row[column] == true)
            row[column] = checked
            if (checked) count++
        }
        checkedCounts[column] = count
        if (rows.isNotEmpty()) fireTableRowsUpdated(0, rowCount - 1)
    }

    fun setBooleanColumn(column: Int, selected: Boolean) {
        if (rows.isEmpty()) {
            return
        }
        for (row in rows) {
            row[column] = selected
        }
        checkedCounts[column] = if (selected) rows.size else 0
        fireTableRowsUpdated(0, rowCount - 1)
    }
}
