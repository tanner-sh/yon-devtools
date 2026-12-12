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
import com.intellij.ui.components.JBTextField
import java.nio.file.LinkOption
import javax.swing.RowFilter
import javax.swing.table.TableRowSorter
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

    private val quickFilter = JBTextField()
    private val onlyChecked = JBCheckBox("仅显示已选")
    private val fileName = JBTextField(prefs["file"].ifBlank { "datadictionary" })
    private val sorter = TableRowSorter(checkableTable.model)
    private val choices = mutableMapOf<String, Boolean>()
    private var requestedNames: Set<String>? = null
    private var loadingTables = false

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
        filterField.textEditor.emptyText.text = "数据库筛选，如 BD_%;SM_% · 回车加载"
        quickFilter.emptyText.text = "本地筛选表名或中文注释"
        checkableTable.table.rowSorter = sorter
        sorter.sortsOnUpdates = true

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
                    cell(quickFilter).align(AlignX.FILL).resizableColumn()
                    cell(onlyChecked)
                    button("反选") { changeVisible(true) }
                    button("仅选筛选结果") { changeVisible(false) }
                    button("粘贴表名…") { pasteNames() }
                    button("查看字段…") { showColumns() }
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
                    label("文件名：")
                    cell(fileName).align(AlignX.FILL).resizableColumn()
                    cell(needFilterDefField)
                    cell(progressBar).align(AlignX.RIGHT)
                }
                row {
                    cell(statusLabel)
                }
            }
        }.apply {
            preferredSize = JBUI.size(880, 620)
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

    private fun showColumns() {
        val settings = loadedConnection
        val row = table().selectedRow.takeIf { it >= 0 } ?: if (table().rowCount == 1) 0 else -1
        if (settings == null || row < 0 || !isCurrentConnection(settings)) {
            UapNotifications.warn(project, "查看字段", "请先加载并选中一行数据表")
            return
        }
        val name = table().getValueAt(row, 2).toString()
        UapBackgroundTasks.runModalSafe(
            project, isDisposedCheck = { isHostDisposed },
            backgroundWork = {
                ClassLoaderUtil.getUapJdbcClassLoader(settings.homePath).use { loader ->
                    DbUtil.getConnection(loader, settings.driverClass, settings.jdbcUrl, settings.user, settings.password)
                        .use { DbUtil.getEngine(it).getAllColumnInfo(it, name, false) }
                }
            },
            onSuccess = { fields ->
                if (isCurrentConnection(settings)) com.tanner.ui.ResultTableDialog(
                    project, "$name · ${fields.size} 个字段",
                    arrayOf("字段", "类型", "可空", "默认值", "备注", "枚举"),
                    fields.map { arrayOf(it.columnName, it.type, it.nullAble, it.defaultValue, it.comment, it.enumValue) }
                ).show()
            },
            errorNotificationTitle = "读取 $name 字段失败"
        )
    }

    fun prefill(names: List<String>) {
        filterField.text = names.joinToString(";")
        requestedNames = names.map { it.uppercase() }.toSet()
    }

    fun filterLoaded(text: String, checkedOnly: Boolean) {
        val query = text.trim()
        sorter.rowFilter = object : RowFilter<BulkTableModel, Int>() {
            override fun include(entry: Entry<out BulkTableModel, out Int>): Boolean =
                (!checkedOnly || entry.getValue(1) == true) && (query.isEmpty() ||
                    entry.getStringValue(2).contains(query, true) || entry.getStringValue(3).contains(query, true))
        }
        if (loadedConnection != null) refreshSelectionSummary()
    }

    fun changeVisible(invert: Boolean) {
        val visible = BooleanArray(checkableTable.totalCount())
        for (i in 0 until sorter.viewRowCount) visible[sorter.convertRowIndexToModel(i)] = true
        checkableTable.model.updateChecks(1) { i, selected ->
            if (invert) selected xor visible[i] else visible[i]
        }
    }

    private fun pasteNames() {
        val text = com.intellij.openapi.ide.CopyPasteManager.getInstance()
            .getContents<String>(java.awt.datatransfer.DataFlavor.stringFlavor).orEmpty()
        val names = text.split(Regex("[,;，；\\s]+")).filter { it.isNotBlank() }.distinct()
        if (names.isEmpty()) {
            UapNotifications.warn(project, "未找到表名", "请先复制表名，以逗号、分号或换行分隔")
            return
        }
        if (loadedConnection == null) {
            prefill(names)
            return
        }
        val keys = names.map { it.uppercase() }.toSet()
        val model = checkableTable.model
        val matched = (0 until model.rowCount).filter { model.getValueAt(it, 2).toString().uppercase() in keys }.toSet()
        if (matched.isEmpty()) {
            UapNotifications.warn(project, "当前结果中没有匹配表", "请检查数据库筛选范围，原有选择已保留")
            return
        }
        if (Messages.showOkCancelDialog(project, "剪贴板中有 ${keys.size} 个表名，匹配 ${matched.size} 张表。替换当前勾选？",
                "批量选择", "替换勾选", "取消", Messages.getQuestionIcon()) == Messages.OK) {
            model.updateChecks(1) { i, _ -> i in matched }
        }
    }

    private fun installListeners() {
        quickFilter.document.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: javax.swing.event.DocumentEvent) = filterLoaded(quickFilter.text, onlyChecked.isSelected)
        })
        filterField.textEditor.document.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: javax.swing.event.DocumentEvent) { requestedNames = null }
        })
        onlyChecked.addActionListener { filterLoaded(quickFilter.text, onlyChecked.isSelected) }
        sorter.addRowSorterListener { if (loadedConnection != null) refreshSelectionSummary() }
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
        setOKButtonText("导出 $checked 张表")
        statusLabel.text = if (total == 0) {
            "当前条件下未找到匹配的数据表"
        } else {
            "共 $total 张表 · 当前显示 ${sorter.viewRowCount} 张 · 已选 $checked 张（含隐藏项）"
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
            trimmedFilter.split(';', '；').map { it.trim() }.filter { it.isNotEmpty() }.toTypedArray()
        }
        if (loadedConnection != settings) clearTableList("正在加载数据表…")
        prefs["pattern"] = trimmedFilter
        loadingTables = true
        updateExportButton()

        UapBackgroundTasks.runModalSafe(
            project = project,
            isDisposedCheck = { isHostDisposed },
            onUiPrepare = {
                loadBtn.isEnabled = false
                filterField.isEnabled = false
                checkableTable.setBusy(true)
            },
            onUiRestore = {
                loadingTables = false
                updateExportButton()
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
                "当前 IDE 不支持 JCEF，无法直接生成 PDF。是否改为导出带表格样式的 HTML 文件？" +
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
        val target = try {
            DataDictionaryExportTool.outputPath(Path.of(targetDirPath).toAbsolutePath(), fileName.text, exportFormat)
        } catch (e: IllegalArgumentException) {
            UapNotifications.warn(project, "导出路径无效", e.message.orEmpty())
            return
        }
        UapBackgroundTasks.runModalSafe(
            project = project, isDisposedCheck = { isHostDisposed },
            onUiPrepare = { setExporting(true) }, onUiRestore = { setExporting(false) },
            backgroundWork = {
                val exists = Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                require(!exists || Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) { "目标不是普通文件：$target" }
                exists
            },
            onSuccess = { exists ->
                if (!isCurrentConnection(settings)) return@runModalSafe
                if (exists && !com.intellij.openapi.ui.MessageDialogBuilder.yesNo(
                        "覆盖数据字典", "文件已存在，确认覆盖？\n$target"
                    ).yesText("覆盖").noText("取消").asWarning().ask(centerPanel)) return@runModalSafe
                startExport(settings, selectedTables, target, exportFormat, requestedFormat, filterDefFields, exists)
            },
            errorNotificationTitle = "无法写入导出位置"
        )
    }

    private fun startExport(
        settings: ConnectionSettings, selectedTables: List<TableInfo>, target: Path,
        exportFormat: String, requestedFormat: String, filterDefFields: Boolean, replace: Boolean
    ) {
        val targetDirPath = target.parent.toString()
        prefs["file"] = target.fileName.toString().substringBeforeLast('.')
        prefs["filterDef"] = filterDefFields
        val pattern = filterField.text.trim()
        prefs["pattern"] = pattern
        prefs["format"] = requestedFormat
        project?.let { UapProjectEnvironment.getInstance(it)?.lastDataDictExportPath = targetDirPath }
        close(OK_EXIT_CODE)

        UapBackgroundTasks.run(
            project = project,
            title = "正在导出数据字典…",
            cancellable = true,
            backgroundWork = { indicator ->
                val start = System.nanoTime()
                Files.createDirectories(target.parent)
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
                DataDictionaryExportTool.writeTo(tables, target, exportFormat, indicator, replace)
                val stats = UapNotifications.exportStats(start, Files.size(target))
                "${tables.size} 张表 · ${tables.sumOf { it.columnInfoList.orEmpty().size }} 个字段 · $stats"
            },
            onSuccess = { summary ->
                UapNotifications.notifyFileExported(
                    project,
                    "数据字典导出完成",
                    "${target.fileName} · $summary",
                    target.toFile()
                )
            },
            onFailure = { error ->
                val names = selectedTables.mapNotNull { it.tableName }
                val owner = project
                val source = settings.dataSourceName
                UapNotifications.exportFailed(owner, "导出数据字典失败", error) {
                    DataDictionaryExportDlg(owner).apply {
                        dataSourceComponent.restoreSelection(source)
                        filterField.text = pattern
                        exportPathField.text = targetDirPath
                        fileName.text = target.fileName.toString().substringBeforeLast('.')
                        exportAsBox.selectedItem = requestedFormat
                        needFilterDefField.isSelected = filterDefFields
                        requestedNames = names.map { it.uppercase() }.toSet()
                    }.show()
                }
            }
        )
    }

    fun clearTableList(status: String) {
        loadedConnection = null
        choices.clear()
        checkableTable.clearRows()
        setOKButtonText("导出…")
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
        val model = checkableTable.model
        if (loadedConnection == settings) {
            for (i in 0 until model.rowCount) choices[model.getValueAt(i, 2).toString()] = model.getValueAt(i, 1) == true
        } else choices.clear()
        loadedConnection = settings
        val requested = requestedNames
        requestedNames = null
        checkableTable.replaceRows(rows.map { row ->
            val name = row[2].toString()
            row.clone().apply { this[1] = requested?.contains(name.uppercase()) ?: choices[name] ?: row[1] }
        })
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
        isOKActionEnabled = !exporting && !loadingTables &&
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
