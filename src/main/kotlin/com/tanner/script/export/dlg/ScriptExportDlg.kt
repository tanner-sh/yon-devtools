package com.tanner.script.export.dlg

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.RowLayout
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.tanner.abs.AbstractDataSourceDialog
import com.tanner.devconfig.action.button.datasource.TestConnectionAction
import com.tanner.devconfig.action.item.DBBoxListener
import com.tanner.devconfig.action.item.DBTypeBoxListener
import com.tanner.devconfig.action.item.DriverBoxListener
import com.tanner.devconfig.ui.DataSourcePanel
import com.tanner.devconfig.util.DataSourceUtil
import com.tanner.script.export.action.ExportAction
import java.awt.event.ActionEvent
import java.io.File
import javax.swing.Action
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JTextField

class ScriptExportDlg(event: AnActionEvent) : AbstractDataSourceDialog(event.project) {

    private val dataSourcePanel = DataSourcePanel(this, false)
    private val testBtn = JButton("测试连接")
    private val exportPathField = TextFieldWithBrowseButton()
    private val heavyNodeCodeText = JBTextField()
    private val lightNodeCodeText = JBTextField()
    private val mdNameText = JBTextField()
    private val mdModuleText = JBTextField()
    private val exportModeComboBox = ComboBox(DefaultComboBoxModel(arrayOf("先删除后导入", "仅插入", "仅删除")))
    private val splitGoCheckBox = JBCheckBox("使用 GO 分割 SQL 语句", true)
    private val centerPanel: DialogPanel
    private var exporting = false

    init {
        dataSourcePanel.dataSourceActions.add(testBtn)

        val desktopDir = File(System.getProperty("user.home"), "Desktop")
        val defaultDir = if (desktopDir.exists()) desktopDir else File(System.getProperty("user.home"))
        exportPathField.text = FileUtil.toSystemDependentName(defaultDir.absolutePath)
        exportPathField.addActionListener {
            val descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor()
                .withTitle("选择脚本导出目录")
            val initialVf = LocalFileSystem.getInstance().findFileByIoFile(File(exportPathField.text))
            val chosen = FileChooser.chooseFile(descriptor, projectContext, initialVf)
            if (chosen != null) {
                exportPathField.text = FileUtil.toSystemDependentName(chosen.path)
            }
        }

        heavyNodeCodeText.emptyText.text = "多个编码以逗号分隔"
        lightNodeCodeText.emptyText.text = "多个编码以逗号分隔"
        mdNameText.emptyText.text = "元数据名称，逗号分隔"
        mdModuleText.emptyText.text = "所属模块名，逗号分隔"

        centerPanel = panel {
            group("数据库连接") {
                row {
                    cell(dataSourcePanel.panel).align(AlignX.FILL)
                }
            }
            group("导出范围") {
                row("重量端节点：") {
                    cell(heavyNodeCodeText).align(AlignX.FILL).resizableColumn()
                    label("轻量端节点：")
                    cell(lightNodeCodeText).align(AlignX.FILL).resizableColumn()
                }.layout(RowLayout.PARENT_GRID)
                row("元数据名称：") {
                    cell(mdNameText).align(AlignX.FILL).resizableColumn()
                    label("元数据模块：")
                    cell(mdModuleText).align(AlignX.FILL).resizableColumn()
                }.layout(RowLayout.PARENT_GRID)
                row {
                    comment("提示：以上导出条件至少填写一项，多个值请使用英文逗号 (,) 分隔")
                }
            }
            group("导出选项") {
                row("保存目录：") {
                    cell(exportPathField)
                        .align(AlignX.FILL)
                        .validationOnApply {
                            if (it.text.isBlank()) ValidationInfo("请选择脚本保存目录", it) else null
                        }
                }
                row("导出模式：") {
                    cell(exportModeComboBox)
                    cell(splitGoCheckBox)
                }
            }
        }.apply {
            preferredSize = JBUI.size(720, 520)
        }

        registerComponents()
        title = "导出 UAP 预置脚本"
        isResizable = true
        init()
        okAction.putValue(Action.NAME, "导出")
        cancelAction.putValue(Action.NAME, "取消")
        initListeners()
        DataSourceUtil.initDataSourceAsync(this)
    }

    private fun registerComponents() {
        addComponent("testBtn", testBtn)
        addComponent("exportPathText", exportPathField.textField)
        addComponent("heavyNodeCodeText", heavyNodeCodeText)
        addComponent("lightNodeCodeText", lightNodeCodeText)
        addComponent("mdNameText", mdNameText)
        addComponent("mdModuleText", mdModuleText)
        addComponent("exportModeComboBox", exportModeComboBox)
        addComponent("spiltGoCheckBox", splitGoCheckBox)
    }

    private fun initListeners() {
        testBtn.addActionListener(TestConnectionAction(this))
        dataSourcePanel.dbBox.addItemListener(DBBoxListener(this))
        dataSourcePanel.dbTypeBox.addItemListener(DBTypeBoxListener(this))
        dataSourcePanel.driverBox.addItemListener(DriverBoxListener(this))
    }

    override fun onDataSourceLoadingChanged(loading: Boolean) {
        updateOkState()
    }

    fun setExporting(exporting: Boolean) {
        this.exporting = exporting
        updateOkState()
    }

    private fun updateOkState() {
        isOKActionEnabled = !isDataSourceLoading && !exporting
    }

    public override fun doValidate(): ValidationInfo? {
        val panelErrors = centerPanel.validateAll()
        if (panelErrors.isNotEmpty()) {
            return panelErrors.first()
        }
        val allEmpty = heavyNodeCodeText.text.isBlank() &&
            lightNodeCodeText.text.isBlank() &&
            mdNameText.text.isBlank() &&
            mdModuleText.text.isBlank()
        if (allEmpty) {
            return ValidationInfo("请至少填写一项节点编码或元数据过滤条件", lightNodeCodeText)
        }
        return null
    }

    override fun doOKAction() {
        val validation = doValidate()
        if (validation != null) {
            return
        }
        ExportAction(this).actionPerformed(ActionEvent(this, ActionEvent.ACTION_PERFORMED, "export"))
    }

    fun closeAfterExport() {
        super.doOKAction()
    }

    override fun getPreferredFocusedComponent(): JComponent = lightNodeCodeText

    override fun getDimensionServiceKey(): String = "uap.script.export.dialog.v3"

    override fun createCenterPanel(): JComponent = centerPanel

    fun exportPathField(): JTextField = exportPathField.textField
    fun heavyNodeCodeField(): JTextField = heavyNodeCodeText
    fun lightNodeCodeField(): JTextField = lightNodeCodeText
    fun metadataNameField(): JTextField = mdNameText
    fun metadataModuleField(): JTextField = mdModuleText
    fun exportModeBox(): JComboBox<String> = exportModeComboBox
    fun splitGoCheckBox(): JCheckBox = splitGoCheckBox
}
