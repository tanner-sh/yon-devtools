package com.tanner.datadictionary.action

import com.tanner.ui.UiPrefs
import com.intellij.icons.AllIcons
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.tanner.base.BusinessException
import com.tanner.base.ClassLoaderUtil
import com.tanner.base.DbUtil
import com.tanner.base.UapProjectEnvironment
import com.tanner.base.YonDevToolsPaths
import com.tanner.datadictionary.entity.TableInfo
import com.tanner.datadictionary.tool.DataDictionaryExportTool
import com.tanner.datadictionary.tool.JcefPdfExporter
import com.tanner.devconfig.ui.DataSourceViewHost
import com.tanner.devconfig.ui.UapDataSourceComponent
import com.tanner.devconfig.util.DataSourceUtil.ConnectionSettings
import com.tanner.ui.BulkTableModel
import com.tanner.ui.CheckableTablePanel
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications
import com.tanner.ui.UapUiComponents
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.Action
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JProgressBar
import javax.swing.JTable
import javax.swing.JTextField

class DataDictionaryExportDlg private constructor(
    private val project: Project?,
    private val dataSourceComponent: UapDataSourceComponent
) : DialogWrapper(project), DataSourceViewHost by dataSourceComponent {

    constructor(project: Project?) : this(
        project,
        UapDataSourceComponent(project, UapDataSourceComponent.Mode.SELECTOR)
    )

    private val prefs = UiPrefs(project, "dictionary")
    private val loadBtn = JButton("加载数据表", AllIcons.Actions.Refresh)
    private val filterField = SearchTextField(true)
    private val exportPathField: TextFieldWithBrowseButton = UapUiComponents.createDirectoryBrowseField(
        project = project,
        chooserTitle = "选择数据字典保存目录"
    )
    private val exportAsBox = ComboBox(arrayOf("pdf", "markdown", "html"))
    private val needFilterDefField = JBCheckBox("过滤自定义项字段 (def1~defN)", true)

    private val checkableTable = CheckableTablePanel(
        model = BulkTableModel(
            arrayOf("序号", "导出", "表名", "表备注"),
            arrayOf(Int::class.javaObjectType, Boolean::class.javaObjectType, String::class.java, String::class.java),
            setOf(1)
        ),
        checkColumnIndex = 1,
        emptyText = "点击“加载数据表”检索当前库表（加载后可直接按键定位）",
        columnWidths = intArrayOf(52, 56, 260, 340)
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
        val environment = project?.let { UapProjectEnvironment.getInstance(it) }
        val defaultDir = YonDevToolsPaths.resolveDefaultExportDir(
            environment?.lastDataDictExportPath,
            environment?.mostRecentExportPath()
        )
        exportPathField.text = FileUtil.toSystemDependentName(defaultDir.toString())
        filterField.text = prefs["pattern"]
        exportAsBox.selectedItem = prefs["format"].ifEmpty { "pdf" }
        needFilterDefField.isSelected = prefs.flag("filterDef", true)
        filterField.textEditor.emptyText.text = "输入表名过滤（支持通配，多条件以分号 ; 分隔），按回车加载"

        centerPanel = panel {
            group("数据源选择") {
                row {
                    cell(dataSourceComponent.component).align(AlignX.FILL)
                }
            }

            group("数据表选择") {
                row {
                    cell(filterField).align(AlignX.FILL).resizableColumn()
                    cell(loadBtn)
                    cell(checkableTable.toolbarComponent)
                }
                row {
                    cell(checkableTable.scrollPane).align(Align.FILL).resizableColumn()
                }.resizableRow()
            }

            group("导出配置") {
                row("保存目录：") {
                    cell(exportPathField).align(AlignX.FILL)
                }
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
            preferredSize = JBUI.size(820, 560)
        }

        title = "导出数据字典"
        isResizable = true
        init()
        okAction.putValue(Action.NAME, "导出…")
        cancelAction.putValue(Action.NAME, "关闭")
        installListeners()
        updateExportButton()
        dataSourceComponent.reloadAsync()
    }

    private fun installListeners() {
        loadBtn.addActionListener { loadTablesAsync() }
        filterField.textEditor.addActionListener { loadTablesAsync() }

        dataSourceComponent.addConnectionChangeListener {
            if (!dataSourceComponent.isDataSourceLoading) {
                clearTableList("数据库连接已更改，请重新点击“加载数据表”")
            }
        }
        dataSourceComponent.addLoadingStateListener { loading ->
            loadBtn.isEnabled = !loading
            updateExportButton()
        }
        dataSourceComponent.addLoadStatusListener { message, error ->
            if (loadedConnection == null && !message.isNullOrBlank()) {
                statusLabel.foreground = if (error) JBColor.RED else UIUtil.getContextHelpForeground()
                statusLabel.text = message
            }
        }

        checkableTable.addCheckStateListener { checked, total ->
            if (loadedConnection != null && !exporting) {
                refreshSelectionSummary(checked, total)
                updateExportButton()
            }
        }
    }

    private fun refreshSelectionSummary(
        checked: Int = checkableTable.countChecked(),
        total: Int = checkableTable.totalCount()
    ) {
        statusLabel.foreground = UIUtil.getContextHelpForeground()
        statusLabel.text = if (total == 0) {
            "当前条件下未找到匹配的数据表"
        } else {
            "已加载 $total 张表，当前勾选 $checked 张"
        }
    }

    private fun loadTablesAsync() {
        if (!loadBtn.isEnabled) return
        val settings = try {
            dataSourceComponent.currentConnectionSettings()
        } catch (e: BusinessException) {
            UapNotifications.warn(project, "无法加载数据表", e.message ?: "请检查数据源配置")
            return
        }

        filterField.addCurrentTextToHistory()
        val trimmedFilter = filterField.text.trim()
        val patterns = if (trimmedFilter.isEmpty()) {
            emptyArray()
        } else {
            trimmedFilter.split(';').filter { it.isNotEmpty() }.toTypedArray()
        }
        clearTableList("正在加载数据表…")

        UapBackgroundTasks.runModalSafe(
            project = project,
            isDisposedCheck = { isHostDisposed },
            onUiPrepare = {
                loadBtn.isEnabled = false
                filterField.isEnabled = false
                checkableTable.setBusy(true)
            },
            onUiRestore = {
                loadBtn.isEnabled = !dataSourceComponent.isDataSourceLoading
                filterField.isEnabled = true
                checkableTable.setBusy(false)
            },
            backgroundWork = {
                val indicator = EmptyProgressIndicator()
                ClassLoaderUtil.getUapJdbcClassLoader(settings.homePath).use { classLoader ->
                    DbUtil.getConnection(
                        classLoader,
                        settings.driverClass,
                        settings.jdbcUrl,
                        settings.user,
                        settings.password
                    ).use { connection ->
                        val engine = DbUtil.getEngine(connection)
                        engine.getAllTableInfo(connection, settings.user, patterns, indicator)
                    }
                }
            },
            onSuccess = { tables ->
                dataSourceComponent.rememberPasswordIfFallback(settings)
                val rows = tables.mapIndexed { idx, info ->
                    arrayOf<Any?>(idx + 1, true, info.tableName, info.comment)
                }
                showLoadedTables(settings, rows)
            },
            onFailure = { err ->
                if (isCurrentConnection(settings)) {
                    statusLabel.foreground = JBColor.RED
                    statusLabel.text = "加载失败：${err.message ?: "连接异常"}"
                    UapNotifications.error(project, "加载数据表失败", err.message ?: err.javaClass.simpleName)
                }
            }
        )
    }

    private fun exportSelectedTablesAsync() {
        val settings = try {
            connectionForExport()
        } catch (e: BusinessException) {
            UapNotifications.warn(project, "请先加载数据表", e.message ?: "请重新加载数据表")
            return
        }

        val model = checkableTable.model
        val selectedTables = ArrayList<TableInfo>()
        for (row in 0 until model.rowCount) {
            if (model.getValueAt(row, 1) == true) {
                val name = model.getValueAt(row, 2)?.toString().orEmpty()
                val comment = model.getValueAt(row, 3)?.toString().orEmpty()
                selectedTables.add(TableInfo(name, comment))
            }
        }
         if (selectedTables.isEmpty()) {
            UapNotifications.warn(project, "未勾选数据表", "请至少勾选一张需要导出的数据表")
            return
        }

        val targetDirPath = exportPathField.text.trim()
        if (targetDirPath.isEmpty()) {
            UapNotifications.warn(project, "未选择保存目录", "请先选择数据字典导出保存目录")
            return
        }

        val requestedFormat = (exportAsBox.selectedItem as? String) ?: "pdf"
        val exportFormat = if (requestedFormat == "pdf" && !JcefPdfExporter.isJcefPdfAvailable()) {
            val choice = Messages.showOkCancelDialog(
                project,
                "当前 IDE 不支持 JCEF，无法直接生成 PDF。是否改为导出带表格样式的 datadictionary.html？" +
                    "\n用浏览器打开后，选择“打印 → 另存为 PDF”即可。已有 PDF 将保持不变。",
                "无法直接导出 PDF",
                "导出 HTML",
                "取消",
                Messages.getWarningIcon()
            )
            if (choice != Messages.OK) return
            "html"
        } else {
            requestedFormat
        }
        val filterDefFields = needFilterDefField.isSelected
        prefs["filterDef"] = filterDefFields
        prefs["pattern"] = filterField.text.trim()
        prefs["format"] = requestedFormat
        project?.let { UapProjectEnvironment.getInstance(it)?.lastDataDictExportPath = targetDirPath }
        close(OK_EXIT_CODE)

        UapBackgroundTasks.run(
            project = project,
            title = "正在导出数据字典…",
            cancellable = true,
            backgroundWork = { indicator ->
                Files.createDirectories(Path.of(targetDirPath))
                val tables = ClassLoaderUtil.getUapJdbcClassLoader(settings.homePath).use { classLoader ->
                    DbUtil.getConnection(
                        classLoader,
                        settings.driverClass,
                        settings.jdbcUrl,
                        settings.user,
                        settings.password
                    ).use { connection ->
                        DataDictionaryExportTool(connection, indicator)
                            .load(selectedTables, filterDefFields)
                    }
                }
                indicator.checkCanceled()
                indicator.text = "正在组装导出数据"
                indicator.isIndeterminate = true
                DataDictionaryExportTool.write(tables, Path.of(targetDirPath), exportFormat, indicator)
            },
            onSuccess = {
                UapNotifications.notifyFileExported(
                    project,
                    "数据字典导出完成",
                    "已导出 ${selectedTables.size} 张表的数据字典 ($exportFormat)",
                    File(targetDirPath)
                )
            },
            errorNotificationTitle = "导出数据字典失败"
        )
    }

    fun clearTableList(status: String) {
        loadedConnection = null
        checkableTable.clearRows()
        statusLabel.foreground = UIUtil.getContextHelpForeground()
        statusLabel.text = status
        updateExportButton()
    }

    fun isCurrentConnection(loaded: ConnectionSettings?): Boolean {
        return try {
            loaded != null && loaded == dataSourceComponent.currentConnectionSettings()
        } catch (_: BusinessException) {
            false
        }
    }

    fun showLoadedTables(settings: ConnectionSettings, rows: List<Array<Any?>>) {
        if (!isCurrentConnection(settings)) {
            return
        }
        loadedConnection = settings
        checkableTable.replaceRows(rows)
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

    private fun updateExportButton() {
        isOKActionEnabled = !exporting &&
            !dataSourceComponent.isDataSourceLoading &&
            loadedConnection != null &&
            checkableTable.countChecked() > 0
    }

    override fun doOKAction() {
        exportSelectedTablesAsync()
    }

    override fun createActions(): Array<Action> = arrayOf(okAction, cancelAction)

    override fun getDimensionServiceKey(): String = "yon.devtools.uap.data.dictionary.dialog"

    override fun getPreferredFocusedComponent(): JComponent = filterField

    override fun createCenterPanel(): JComponent = centerPanel

    override fun dispose() {
        Disposer.dispose(dataSourceComponent)
        super.dispose()
    }

    fun loadButton(): JButton = loadBtn
    fun table(): JTable = checkableTable.table
    fun filterField(): JTextField = filterField.textEditor
    fun exportPathField(): JTextField = exportPathField.textField
    fun exportFormatBox(): JComboBox<String> = exportAsBox
    fun filterDefaultFieldsCheckBox(): JCheckBox = needFilterDefField
    fun progressBar(): JProgressBar = progressBar
    fun statusLabel(): JLabel = statusLabel
}
