package com.tanner.script.export.dlg

import com.tanner.ui.UiPrefs
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.RowLayout
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.tanner.base.BusinessException
import com.tanner.base.UapProjectEnvironment
import com.tanner.base.YonDevToolsPaths
import com.tanner.devconfig.ui.UapDataSourceComponent
import com.tanner.script.export.util.ScriptExportTool
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications
import com.tanner.ui.UapUiComponents
import java.io.File
import javax.swing.Action
import javax.swing.DefaultComboBoxModel
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JTextField

class ScriptExportDlg private constructor(private val project: com.intellij.openapi.project.Project?) : DialogWrapper(project) {
    constructor(event: AnActionEvent) : this(event.project)
    private val dataSourceComponent = UapDataSourceComponent(project, UapDataSourceComponent.Mode.SELECTOR)

    private val exportPathField: TextFieldWithBrowseButton = UapUiComponents.createDirectoryBrowseField(
        project = project,
        chooserTitle = "选择脚本导出目录"
    )
    private val heavyNodeCodeText = JBTextField()
    private val lightNodeCodeText = JBTextField()
    private val mdNameText = JBTextField()
    private val mdModuleText = JBTextField()
    private val exportModeComboBox = ComboBox(DefaultComboBoxModel(arrayOf("先删除后导入", "仅插入", "仅删除")))
    private val splitGoCheckBox = JBCheckBox("使用 GO 分割 SQL 语句", true)
    private val centerPanel: DialogPanel
    private var exporting = false

    init {
        val environment = project?.let { UapProjectEnvironment.getInstance(it) }
        val defaultDir = YonDevToolsPaths.resolveDefaultExportDir(
            environment?.lastScriptExportPath,
            environment?.mostRecentExportPath()
        )
        exportPathField.text = FileUtil.toSystemDependentName(defaultDir.toString())

        val prefs = UiPrefs(project, "script")
        splitGoCheckBox.isSelected = prefs.flag("split", true)
        exportModeComboBox.selectedIndex = prefs["mode"].toIntOrNull()?.takeIf { it in 0..2 } ?: 0
        heavyNodeCodeText.text = prefs["heavy"]
        lightNodeCodeText.text = prefs["light"]
        mdNameText.text = prefs["name"]
        mdModuleText.text = prefs["module"]
        heavyNodeCodeText.emptyText.text = "多个编码以逗号分隔"
        lightNodeCodeText.emptyText.text = "多个编码以逗号分隔"
        mdNameText.emptyText.text = "元数据名称，逗号分隔"
        mdModuleText.emptyText.text = "所属模块名，逗号分隔"

        centerPanel = panel {
            group("数据源选择") {
                row {
                    cell(dataSourceComponent.component).align(AlignX.FILL)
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
            preferredSize = JBUI.size(700, 390)
        }

        dataSourceComponent.addLoadingStateListener { updateOkState() }

        title = "导出 UAP 预置脚本"
        isResizable = true
        init()
        okAction.putValue(Action.NAME, "导出")
        cancelAction.putValue(Action.NAME, "取消")
        dataSourceComponent.reloadAsync()
    }

    private fun updateOkState() {
        isOKActionEnabled = !dataSourceComponent.isDataSourceLoading && !exporting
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
        if (doValidate() != null) {
            return
        }
        val exportPath = exportPathField.text.trim()
        val settings = try {
            dataSourceComponent.currentConnectionSettings()
        } catch (e: BusinessException) {
            UapNotifications.warn(project, "数据源参数无效", e.message ?: "请检查数据源配置")
            return
        }

        val heavyNodeCode = heavyNodeCodeText.text.trim()
        val lightNodeCode = lightNodeCodeText.text.trim()
        val mdName = mdNameText.text.trim()
        val mdModule = mdModuleText.text.trim()
        val exportMode = exportModeComboBox.selectedIndex
        val splitGo = splitGoCheckBox.isSelected

        UiPrefs(project, "script").apply {
            this["mode"] = exportMode
            this["split"] = splitGo
            this["heavy"] = heavyNodeCode
            this["light"] = lightNodeCode
            this["name"] = mdName
            this["module"] = mdModule
        }
        project?.let { UapProjectEnvironment.getInstance(it)?.lastScriptExportPath = exportPath }
        close(OK_EXIT_CODE)

        UapBackgroundTasks.run(
            project = project,
            title = "正在导出 UAP SQL 脚本…",
            cancellable = true,
            backgroundWork = { indicator ->
                indicator.isIndeterminate = true
                val start = System.nanoTime()
                val files = ScriptExportTool(
                    settings.homePath,
                    settings.driverClass,
                    settings.jdbcUrl,
                    settings.user,
                    settings.password,
                    exportMode,
                    splitGo
                ).export(exportPath, heavyNodeCode, lightNodeCode, mdName, mdModule, indicator)
                val summary = UapNotifications.exportStats(start, files.sumOf { it.length() })
                files to summary
            },
            onSuccess = { (files, stats) ->
                dataSourceComponent.rememberPasswordIfFallback(settings)
                UapNotifications.notifyFileExported(
                    project,
                    "SQL 脚本导出完成",
                    "${files.size} 个 SQL 文件 · $stats",
                    files.singleOrNull() ?: File(exportPath)
                )
            },
            onFailure = { error ->
                val owner = project
                val source = settings.dataSourceName
                UapNotifications.exportFailed(owner, "导出脚本失败", error) {
                    ScriptExportDlg(owner).apply {
                        dataSourceComponent.restoreSelection(source)
                        exportPathField.text = exportPath
                        exportModeComboBox.selectedIndex = exportMode
                        splitGoCheckBox.isSelected = splitGo
                        heavyNodeCodeText.text = heavyNodeCode
                        lightNodeCodeText.text = lightNodeCode
                        mdNameText.text = mdName
                        mdModuleText.text = mdModule
                    }.show()
                }
            }
        )
    }

    override fun getPreferredFocusedComponent(): JComponent = lightNodeCodeText

    override fun getDimensionServiceKey(): String = "yon.devtools.uap.script.export.dialog"

    override fun createCenterPanel(): JComponent = centerPanel

    override fun dispose() {
        Disposer.dispose(dataSourceComponent)
        super.dispose()
    }

    fun exportPathField(): JTextField = exportPathField.textField
    fun heavyNodeCodeField(): JTextField = heavyNodeCodeText
    fun lightNodeCodeField(): JTextField = lightNodeCodeText
    fun metadataNameField(): JTextField = mdNameText
    fun metadataModuleField(): JTextField = mdModuleText
    fun exportModeBox(): JComboBox<String> = exportModeComboBox
    fun splitGoCheckBox(): JCheckBox = splitGoCheckBox
}
