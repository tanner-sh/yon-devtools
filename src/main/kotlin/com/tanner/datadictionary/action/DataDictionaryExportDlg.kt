package com.tanner.datadictionary.action

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.tanner.abs.AbstractDataSourceDialog
import com.tanner.base.BusinessException
import com.tanner.devconfig.action.button.datasource.TestConnectionAction
import com.tanner.devconfig.action.item.DBBoxListener
import com.tanner.devconfig.action.item.DBTypeBoxListener
import com.tanner.devconfig.action.item.DriverBoxListener
import com.tanner.devconfig.ui.DataSourcePanel
import com.tanner.devconfig.util.DataSourceUtil
import com.tanner.devconfig.util.DataSourceUtil.ConnectionSettings
import com.tanner.ui.BulkTableModel
import com.tanner.ui.TableUiSupport
import java.awt.event.ActionEvent
import javax.swing.Action
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JProgressBar
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.event.DocumentEvent

class DataDictionaryExportDlg(project: Project?) : AbstractDataSourceDialog(project) {

    private val dataSourcePanel = DataSourcePanel(this, false)
    private val testBtn = JButton("测试连接")
    private val loadBtn = JButton("加载数据表", AllIcons.Actions.Refresh)
    private val filterField = SearchTextField(true)
    private val exportAsBox = ComboBox(arrayOf("pdf", "markdown", "html"))
    private val needFilterDefField = JBCheckBox("过滤自定义项字段 (def1~defN)", true)

    private val dbTable = JBTable(
        BulkTableModel(
            arrayOf("序号", "导出", "表名", "表备注"),
            arrayOf(Int::class.javaObjectType, Boolean::class.javaObjectType, String::class.java, String::class.java),
            setOf(1)
        )
    )

    private val progressBar = JProgressBar().apply {
        preferredSize = JBUI.size(150, 16)
        isVisible = false
    }
    private val statusLabel = JBLabel("尚未加载数据表").apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.smallFont()
    }

    private var loadedConnection: ConnectionSettings? = null
    private var exporting = false
    private val centerPanel: DialogPanel

    init {
        dataSourcePanel.dataSourceActions.add(testBtn)
        filterField.textEditor.emptyText.text = "输入表名过滤（支持通配，多条件以分号 ; 分隔），按回车加载"

        TableUiSupport.configureNativeTable(dbTable, "点击“加载数据表”检索当前库表（加载后可直接按键定位）", 52, 56, 260, 340)

        val selectionToolbar = TableUiSupport.createInlineActionToolbar(
            dbTable,
            TableUiSupport.selectAllAction {
                SelectAllAction(this).actionPerformed(ActionEvent(dbTable, ActionEvent.ACTION_PERFORMED, "selectAll"))
            },
            TableUiSupport.unselectAllAction {
                DeSelectAllAction(this).actionPerformed(ActionEvent(dbTable, ActionEvent.ACTION_PERFORMED, "unselectAll"))
            }
        )

        centerPanel = panel {
            collapsibleGroup("数据库连接") {
                row {
                    cell(dataSourcePanel.panel).align(AlignX.FILL)
                }
            }.apply {
                expanded = true
            }

            group("数据表选择") {
                row {
                    cell(filterField).align(AlignX.FILL).resizableColumn()
                    cell(loadBtn)
                    cell(selectionToolbar)
                }
                row {
                    cell(JBScrollPane(dbTable)).align(Align.FILL).resizableColumn()
                }.resizableRow()
            }

            group("导出配置") {
                row("输出格式：") {
                    cell(exportAsBox)
                    cell(needFilterDefField)
                    cell(progressBar).align(AlignX.RIGHT).resizableColumn()
                }
                row {
                    cell(statusLabel)
                }
            }
        }.apply {
            preferredSize = JBUI.size(840, 620)
        }

        registerComponents()
        title = "导出数据字典"
        isResizable = true
        init()
        okAction.putValue(Action.NAME, "导出…")
        cancelAction.putValue(Action.NAME, "关闭")
        initListeners()
        updateExportButton()
        DataSourceUtil.initDataSourceAsync(this)
    }

    private fun registerComponents() {
        addComponent("testBtn", testBtn)
        addComponent("loadBtn", loadBtn)
        addComponent("dbTable", dbTable)
        addComponent("filterTextField", filterField.textEditor)
        addComponent("exportAsBox", exportAsBox)
        addComponent("needFilterDefField", needFilterDefField)
        addComponent("progressBar", progressBar)
        addComponent("statusLabel", statusLabel)
    }

    private fun initListeners() {
        testBtn.addActionListener(TestConnectionAction(this))
        dataSourcePanel.dbBox.addItemListener(DBBoxListener(this))
        dataSourcePanel.dbTypeBox.addItemListener(DBTypeBoxListener(this))
        dataSourcePanel.driverBox.addItemListener(DriverBoxListener(this))
        loadBtn.addActionListener(LoadAction(this))
        filterField.textEditor.addActionListener(LoadAction(this))

        listOf(databaseBox(), databaseTypeBox(), driverBox()).forEach { combo ->
            combo.addItemListener { connectionChanged() }
        }
        val connectionListener = object : DocumentAdapter() {
            override fun textChanged(event: DocumentEvent) {
                connectionChanged()
            }
        }
        listOf(hostField(), portField(), databaseNameField(), userField(), passwordField()).forEach { field ->
            field.document.addDocumentListener(connectionListener)
        }

        dbTable.model.addTableModelListener {
            if (loadedConnection != null && !exporting) {
                refreshSelectionSummary()
                updateExportButton()
            }
        }
    }

    private fun refreshSelectionSummary() {
        val total = dbTable.model.rowCount
        if (total == 0) {
            statusLabel.text = "当前条件下未找到匹配的数据表"
            return
        }
        var checked = 0
        for (i in 0 until total) {
            if (dbTable.model.getValueAt(i, 1) == true) {
                checked++
            }
        }
        statusLabel.foreground = UIUtil.getContextHelpForeground()
        statusLabel.text = "已加载 $total 张表，当前勾选 $checked 张"
    }

    override fun onDataSourceLoadStatus(message: String?, error: Boolean) {
        if (loadedConnection == null && !message.isNullOrBlank()) {
            statusLabel.foreground = if (error) JBColor.RED else UIUtil.getContextHelpForeground()
            statusLabel.text = message
        }
    }

    private fun connectionChanged() {
        if (!isDataSourceLoading) {
            clearTableList("数据库连接已更改，请重新点击“加载数据表”")
        }
    }

    fun clearTableList(status: String) {
        loadedConnection = null
        (dbTable.model as BulkTableModel).clearRows()
        statusLabel.foreground = UIUtil.getContextHelpForeground()
        statusLabel.text = status
        updateExportButton()
    }

    fun isCurrentConnection(loaded: ConnectionSettings?): Boolean {
        return try {
            loaded != null && loaded == DataSourceUtil.getConnectionSettings(this)
        } catch (_: BusinessException) {
            false
        }
    }

    fun showLoadedTables(settings: ConnectionSettings, rows: List<Array<Any?>>) {
        if (!isCurrentConnection(settings)) {
            return
        }
        loadedConnection = settings
        (dbTable.model as BulkTableModel).replaceRows(rows)
        refreshSelectionSummary()
        updateExportButton()
    }

    @Throws(BusinessException::class)
    fun connectionForExport(): ConnectionSettings {
        val current = loadedConnection
        if (current == null || !isCurrentConnection(current)) {
            clearTableList("数据库连接已更改，请重新加载数据表")
            throw BusinessException("请先加载当前连接的数据表")
        }
        return current
    }

    fun setExporting(exporting: Boolean) {
        this.exporting = exporting
        progressBar.isVisible = exporting
        updateExportButton()
    }

    private fun countCheckedRows(): Int {
        var count = 0
        val model = dbTable.model
        for (i in 0 until model.rowCount) {
            if (model.getValueAt(i, 1) == true) {
                count++
            }
        }
        return count
    }

    private fun updateExportButton() {
        isOKActionEnabled = !exporting && loadedConnection != null && countCheckedRows() > 0
    }

    override fun doOKAction() {
        ExportAction(this).actionPerformed(ActionEvent(this, ActionEvent.ACTION_PERFORMED, "export"))
    }

    override fun createActions(): Array<Action> = arrayOf(okAction, cancelAction)

    override fun getDimensionServiceKey(): String = "uap.data.dictionary.dialog.v3"

    override fun getPreferredFocusedComponent(): JComponent = filterField

    override fun createCenterPanel(): JComponent = centerPanel

    fun loadButton(): JButton = loadBtn
    fun table(): JTable = dbTable
    fun filterField(): JTextField = filterField.textEditor
    fun exportFormatBox(): JComboBox<String> = exportAsBox
    fun filterDefaultFieldsCheckBox(): JCheckBox = needFilterDefField
    fun progressBar(): JProgressBar = progressBar
    fun statusLabel(): JLabel = statusLabel
}
