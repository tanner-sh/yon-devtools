package com.tanner.langsearch

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.Disposer
import com.intellij.util.ui.JBUI
import javax.swing.Action
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JTable
import javax.swing.JTextField

class LangSearchDlg(event: AnActionEvent) : DialogWrapper(event.project) {

    private val searchPanel = LangSearchPanel(event.project).apply {
        preferredSize = JBUI.size(1000, 520)
    }

    init {
        title = "多语检索"
        isResizable = true
        init()
        cancelAction.putValue(Action.NAME, "关闭")
    }

    override fun getDimensionServiceKey(): String = "uap.language.search.dialog.v4"

    override fun getPreferredFocusedComponent(): JComponent = searchPanel.searchField

    override fun createCenterPanel(): JComponent = searchPanel

    override fun createActions(): Array<Action> = arrayOf(cancelAction)

    override fun dispose() {
        Disposer.dispose(searchPanel)
        super.dispose()
    }

    fun searchTextField(): JTextField = searchPanel.searchField.textEditor
    fun searchButton(): JButton = searchPanel.searchBtn
    fun resultTable(): JTable = searchPanel.resultTable
    fun statusLabel(): JLabel = searchPanel.statusLabel
}
