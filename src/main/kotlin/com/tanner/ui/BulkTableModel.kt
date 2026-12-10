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
        rows[row][column] = value
        fireTableCellUpdated(row, column)
    }

    override fun isCellEditable(row: Int, column: Int): Boolean {
        return editableColumns.contains(column)
    }

    fun replaceRows(rows: List<Array<Any?>>) {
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
        fireTableDataChanged()
    }

    fun setBooleanColumn(column: Int, selected: Boolean) {
        if (rows.isEmpty()) {
            return
        }
        for (row in rows) {
            row[column] = selected
        }
        fireTableRowsUpdated(0, rowCount - 1)
    }
}
