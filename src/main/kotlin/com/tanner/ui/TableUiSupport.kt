package com.tanner.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.ui.TableSpeedSearch
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import javax.swing.JComponent

object TableUiSupport {

    @JvmStatic
    fun configureNativeTable(table: JBTable, emptyText: String, vararg columnWidths: Int) {
        table.setStriped(true)
        table.setShowVerticalLines(false)
        table.setShowHorizontalLines(false)
        table.rowHeight = JBUI.scale(26)
        table.autoCreateRowSorter = true
        table.fillsViewportHeight = true
        table.emptyText.text = emptyText
        TableSpeedSearch.installOn(table)

        val columnModel = table.columnModel
        for (i in columnWidths.indices) {
            if (i < columnModel.columnCount && columnWidths[i] > 0) {
                val scaled = JBUI.scale(columnWidths[i])
                columnModel.getColumn(i).preferredWidth = scaled
                if (columnWidths[i] <= 64) {
                    columnModel.getColumn(i).maxWidth = JBUI.scale(columnWidths[i] + 24)
                }
            }
        }
    }

    @JvmStatic
    fun createInlineActionToolbar(targetComponent: JComponent, vararg actions: AnAction): JComponent {
        val group = DefaultActionGroup().apply {
            actions.forEach { add(it) }
        }
        val toolbar = ActionManager.getInstance()
            .createActionToolbar(ActionPlaces.TOOLBAR, group, true)
        toolbar.targetComponent = targetComponent
        toolbar.component.isOpaque = false
        toolbar.component.border = JBUI.Borders.empty()
        return toolbar.component
    }

    @JvmStatic
    fun simpleAction(
        text: String,
        description: String,
        icon: javax.swing.Icon?,
        isEnabledSupplier: (() -> Boolean)? = null,
        handler: () -> Unit
    ): AnAction {
        return object : AnAction(text, description, icon) {
            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

            override fun update(e: AnActionEvent) {
                if (isEnabledSupplier != null) {
                    e.presentation.isEnabled = isEnabledSupplier.invoke()
                }
            }

            override fun actionPerformed(e: AnActionEvent) {
                handler()
            }
        }
    }

    @JvmStatic
    fun selectAllAction(onSelectAll: () -> Unit): AnAction =
        simpleAction("全选", "选中全部条目", AllIcons.Actions.Selectall, null, onSelectAll)

    @JvmStatic
    fun unselectAllAction(onUnselectAll: () -> Unit): AnAction =
        simpleAction("取消全选", "取消选中全部条目", AllIcons.Actions.Unselectall, null, onUnselectAll)
}
