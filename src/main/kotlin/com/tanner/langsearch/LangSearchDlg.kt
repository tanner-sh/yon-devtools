package com.tanner.langsearch

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.util.ui.JBUI
import com.tanner.abs.AbstractDataSourceDialog
import javax.swing.Action
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JTable
import javax.swing.JTextField

class LangSearchDlg(event: AnActionEvent) : AbstractDataSourceDialog(event.project) {

    private val searchPanel = LangSearchPanel(event.project).apply {
        preferredSize = JBUI.size(1000, 520)
    }

    init {
        registerComponents()
        title = "多语检索"
        isResizable = true
        init()
        cancelAction.putValue(Action.NAME, "关闭")
    }

    private fun registerComponents() {
        addComponent("searchTextField", searchPanel.searchField.textEditor)
        addComponent("searchBtn", searchPanel.searchBtn)
        addComponent("searchResultTable", searchPanel.resultTable)
        addComponent("statusLabel", searchPanel.statusLabel)
    }

    override fun getDimensionServiceKey(): String = "uap.language.search.dialog.v3"

    override fun getPreferredFocusedComponent(): JComponent = searchPanel.searchField

    override fun createCenterPanel(): JComponent = searchPanel

    override fun createActions(): Array<Action> = arrayOf(cancelAction)

    override fun dispose() {
        searchPanel.dispose()
        super.dispose()
    }

    fun searchTextField(): JTextField = searchPanel.searchField.textEditor
    fun searchButton(): JButton = searchPanel.searchBtn
    fun resultTable(): JTable = searchPanel.resultTable
    fun statusLabel(): JLabel = searchPanel.statusLabel
}
