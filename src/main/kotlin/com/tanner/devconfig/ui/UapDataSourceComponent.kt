package com.tanner.devconfig.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.MessageType
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.RowLayout
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.tanner.base.BusinessException
import com.tanner.base.ClassLoaderUtil
import com.tanner.base.DbUtil
import com.tanner.base.UapProjectEnvironment
import com.tanner.dbdriver.entity.DatabaseDriverInfo
import com.tanner.dbdriver.entity.DriverInfo
import com.tanner.devconfig.util.DataSourceUtil
import com.tanner.devconfig.util.DataSourceUtil.ConnectionSettings
import com.tanner.devconfig.util.SysConfigLauncher
import com.tanner.devconfig.util.UapDataSourceCredentialStore
import com.tanner.devconfig.util.UapPasswordDecoder
import com.tanner.prop.entity.DataSourceMeta
import com.tanner.prop.entity.ToolUtils
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.ItemEvent
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JPanel
import javax.swing.JTextField
import javax.swing.JToggleButton
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent
import javax.swing.table.DefaultTableModel

/**
 * Reusable UAP datasource UI component available in two modes:
 * - [Mode.MANAGER]: Read-only datasource overview table + connection inspector + one-click native `SysConfig` launcher.
 * - [Mode.SELECTOR]: Single-row compact selector with connection summary + on-demand collapsible in-memory override fields.
 */
class UapDataSourceComponent @JvmOverloads constructor(
    override val projectContext: Project?,
    val mode: Mode = Mode.SELECTOR,
    private val homePathSupplier: () -> String? = {
        UapProjectEnvironment.getInstance(projectContext)?.uapHomePath
    }
) : DataSourceViewHost, Disposable {

    enum class Mode {
        MANAGER,
        SELECTOR
    }

    private val dbDriverMap = HashMap<String, DatabaseDriverInfo>()
    private val dsMetaMap = LinkedHashMap<String, DataSourceMeta>()
    private val driverMap = HashMap<String, DriverInfo>()
    private val loadingState = AtomicBoolean(false)
    private val loadVersionCounter = AtomicLong(0)
    private val disposedState = AtomicBoolean(false)

    private var loadedHome: String? = null
    private var loadedXmlBytes: ByteArray? = null
    override var currMeta: DataSourceMeta? = null

    val dbBox: ComboBox<String> = ComboBox()
    val dbTypeBox: ComboBox<String> = ComboBox()
    val driverBox: ComboBox<String> = ComboBox()
    val hostText: JBTextField = JBTextField()
    val portText: JBTextField = JBTextField()
    val dbNameText: JBTextField = JBTextField()
    val oidText: JBTextField = JBTextField()
    val userText: JBTextField = JBTextField()
    val pwdText: JBPasswordField = JBPasswordField()
    private val defaultPwdEchoChar: Char = pwdText.echoChar.takeIf { it != 0.toChar() } ?: '\u2022'
    val togglePwdBtn: JToggleButton = JToggleButton(AllIcons.Actions.Show).apply {
        toolTipText = "显示解密后的明文密码"
        isFocusable = false
        margin = JBUI.insets(2, 4)
    }
    val copyPwdBtn: JButton = JButton(AllIcons.Actions.Copy).apply {
        toolTipText = "复制解密后的明文密码"
        isFocusable = false
        margin = JBUI.insets(2, 4)
    }
    val baseChx: JBCheckBox = JBCheckBox("基准库").apply { isEnabled = false }
    val devChx: JBCheckBox = JBCheckBox("开发库 (design)").apply { isEnabled = false }

    val testBtn: JButton = JButton("测试连接")
    val refreshBtn: JButton = JButton("刷新", AllIcons.Actions.Refresh)
    val sysConfigBtn: JButton = JButton("启动 SysConfig 配置…", AllIcons.General.ExternalTools)

    val overviewTableModel: DefaultTableModel = object : DefaultTableModel(
        arrayOf("数据源", "角色", "数据库类型", "连接地址", "用户名", "密码状态"),
        0
    ) {
        override fun isCellEditable(row: Int, column: Int): Boolean = false
    }

    val overviewTable: JBTable = JBTable(overviewTableModel).apply {
        selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
        emptyText.text = "尚未加载数据源（可点击右上角“启动 SysConfig 配置…”维护 prop.xml）"
        rowHeight = JBUI.scale(24)
        tableHeader.reorderingAllowed = false
    }

    private val compactSummaryLabel = JBLabel("").apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.smallFont()
    }

    private val connectionChangeListeners = mutableListOf<() -> Unit>()
    private val mutationListeners = mutableListOf<() -> Unit>()
    private val loadingStateListeners = mutableListOf<(Boolean) -> Unit>()
    private val loadStatusListeners = mutableListOf<(String?, Boolean) -> Unit>()

    private var populatingFields = false
    private var syncingOverviewSelection = false
    private var currentFieldsModified = false

    val component: JPanel

    init {
        hostText.emptyText.text = "例如 127.0.0.1"
        portText.emptyText.text = "端口"
        dbNameText.emptyText.text = "数据库 / 实例名"
        oidText.emptyText.text = "两位字母，如 XX"
        userText.emptyText.text = "数据库用户名"

        if (mode == Mode.MANAGER) {
            configureReadOnlyDetailControls()
            configureOverviewColumnWidths()
        }

        component = when (mode) {
            Mode.MANAGER -> buildManagerPanel()
            Mode.SELECTOR -> buildCompactSelectorPanel()
        }

        installInternalListeners()
    }

    private fun configureReadOnlyDetailControls() {
        listOf(hostText, portText, dbNameText, oidText, userText).forEach { field ->
            field.isEditable = false
        }
        pwdText.isEditable = false
        dbTypeBox.isEnabled = false
        driverBox.isEnabled = false
    }

    private fun configureOverviewColumnWidths() {
        val columnModel = overviewTable.columnModel
        if (columnModel.columnCount >= 6) {
            columnModel.getColumn(0).preferredWidth = JBUI.scale(110)
            columnModel.getColumn(1).preferredWidth = JBUI.scale(90)
            columnModel.getColumn(2).preferredWidth = JBUI.scale(110)
            columnModel.getColumn(3).preferredWidth = JBUI.scale(280)
            columnModel.getColumn(4).preferredWidth = JBUI.scale(90)
            columnModel.getColumn(5).preferredWidth = JBUI.scale(100)
        }
    }

    private fun buildManagerPanel(): JPanel {
        val topActions = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(testBtn)
            add(refreshBtn)
            add(sysConfigBtn)
        }
        val tableScrollPane = JBScrollPane(overviewTable).apply {
            preferredSize = Dimension(JBUI.scale(760), JBUI.scale(150))
            minimumSize = Dimension(JBUI.scale(400), JBUI.scale(120))
        }
        val hintLabel = JBLabel("数据源增删改、中间件端口与密码加密统一由 NC Home 自带的 SysConfig 工具维护；关闭 SysConfig 后将自动刷新。").apply {
            foreground = UIUtil.getContextHelpForeground()
            font = JBUI.Fonts.smallFont()
        }

        return panel {
            row("当前数据源：") {
                cell(dbBox).align(AlignX.FILL).resizableColumn()
                cell(topActions)
            }
            row {
                cell(hintLabel)
            }
            row {
                cell(tableScrollPane).align(Align.FILL).resizableColumn()
            }.resizableRow()
            collapsibleGroup("连接参数详情（只读预览）") {
                buildConnectionDetailRows(this)
                row("数据源角色：") {
                    cell(devChx)
                    cell(baseChx)
                }
            }.apply {
                expanded = true
            }
        }
    }

    private fun buildCompactSelectorPanel(): JPanel {
        return panel {
            row("数据源：") {
                cell(dbBox).align(AlignX.FILL).resizableColumn()
                cell(compactSummaryLabel)
                cell(testBtn)
            }
            collapsibleGroup("临时调整连接参数") {
                buildConnectionDetailRows(this)
            }.apply {
                expanded = false
            }
        }
    }

    private fun buildConnectionDetailRows(builder: com.intellij.ui.dsl.builder.Panel) {
        with(builder) {
            row("数据库类型：") {
                cell(dbTypeBox).align(AlignX.FILL).resizableColumn()
                label("驱动类型：")
                cell(driverBox).align(AlignX.FILL).resizableColumn()
            }.layout(RowLayout.PARENT_GRID)
            row("主机地址：") {
                cell(hostText).align(AlignX.FILL).resizableColumn()
                label("端口：")
                cell(portText).align(AlignX.FILL).resizableColumn()
            }.layout(RowLayout.PARENT_GRID)
            row("数据库名：") {
                cell(dbNameText).align(AlignX.FILL).resizableColumn()
                label("OID 标识：")
                cell(oidText).align(AlignX.FILL).resizableColumn()
            }.layout(RowLayout.PARENT_GRID)
            row("用户名：") {
                cell(userText).align(AlignX.FILL).resizableColumn()
                label("密码：")
                val pwdActions = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(2), 0)).apply {
                    isOpaque = false
                    add(togglePwdBtn)
                    add(copyPwdBtn)
                }
                val pwdContainer = JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
                    isOpaque = false
                    add(pwdText, BorderLayout.CENTER)
                    add(pwdActions, BorderLayout.EAST)
                }
                cell(pwdContainer).align(AlignX.FILL).resizableColumn()
            }.layout(RowLayout.PARENT_GRID)
        }
    }

    private fun installInternalListeners() {
        dbBox.addItemListener { event ->
            if (event.stateChange == ItemEvent.SELECTED) {
                val dsName = dbBox.selectedItem as? String
                if (mode == Mode.SELECTOR && !isDataSourceLoading && !populatingFields && currentFieldsModified) {
                    val previousMeta = currMeta
                    if (previousMeta != null && dsMetaMap[previousMeta.dataSourceName] === previousMeta) {
                        try {
                            DataSourceUtil.syncCurrDataSourceValue(this)
                        } catch (_: BusinessException) {
                            // Keep user in-flight values if current selection had incomplete driver/url
                        }
                    }
                }
                populatingFields = true
                try {
                    setPasswordVisible(false)
                    if (!dsName.isNullOrBlank() && dsMetaMap.containsKey(dsName)) {
                        currMeta = dsMetaMap[dsName]
                        DataSourceUtil.fillDataSourceMeta(this)
                        syncOverviewTableSelection(dsName)
                    }
                    currentFieldsModified = false
                } finally {
                    populatingFields = false
                }
                refreshCompactSummary()
                fireConnectionChanged()
            }
        }

        dbBox.addPropertyChangeListener("model") {
            if (!isDataSourceLoading && currMeta == null) {
                val dsName = dbBox.selectedItem as? String
                if (!dsName.isNullOrBlank() && dsMetaMap.containsKey(dsName)) {
                    populatingFields = true
                    try {
                        currMeta = dsMetaMap[dsName]
                        DataSourceUtil.fillDataSourceMeta(this)
                    } finally {
                        populatingFields = false
                    }
                    refreshCompactSummary()
                    fireConnectionChanged()
                }
            }
            if (mode == Mode.MANAGER) {
                rebuildOverviewTableRows()
            }
        }

        if (mode == Mode.MANAGER) {
            overviewTable.selectionModel.addListSelectionListener { event ->
                if (!event.valueIsAdjusting && !syncingOverviewSelection && !isDataSourceLoading) {
                    val row = overviewTable.selectedRow
                    if (row in 0 until overviewTableModel.rowCount) {
                        val dsName = overviewTableModel.getValueAt(row, 0)?.toString()
                        if (!dsName.isNullOrEmpty() && dbBox.selectedItem != dsName) {
                            dbBox.selectedItem = dsName
                        }
                    }
                }
            }
            refreshBtn.addActionListener { reloadAsync() }
            sysConfigBtn.addActionListener {
                SysConfigLauncher.launch(
                    project = projectContext,
                    rawHomePath = resolveHomePath(),
                    parentComponent = component,
                    onExited = { reloadAsync() }
                )
            }
        }

        togglePwdBtn.addActionListener {
            setPasswordVisible(togglePwdBtn.isSelected)
        }
        copyPwdBtn.addActionListener {
            val plain = String(pwdText.password)
            if (plain.isEmpty()) {
                val msg = "当前数据源密码为空或未解密"
                if (copyPwdBtn.isShowing) {
                    UapNotifications.showInlineBalloon(copyPwdBtn, msg, MessageType.WARNING)
                } else {
                    UapNotifications.warn(projectContext, "无法复制密码", msg)
                }
            } else {
                CopyPasteManager.getInstance().setContents(StringSelection(plain))
                if (copyPwdBtn.isShowing) {
                    UapNotifications.showInlineBalloon(copyPwdBtn, "已复制解密后的明文密码到剪贴板", MessageType.INFO)
                } else {
                    UapNotifications.info(projectContext, "已复制密码", "解密后的明文密码已复制到剪贴板")
                }
            }
        }

        dbTypeBox.addItemListener { event ->
            if (event.stateChange == ItemEvent.SELECTED) {
                onSelectedDatabaseTypeChanged()
                if (mode == Mode.SELECTOR && !populatingFields && !isDataSourceLoading) {
                    currentFieldsModified = true
                    fireMutated()
                }
            }
        }

        dbTypeBox.addPropertyChangeListener("model") {
            if (!isDataSourceLoading && currMeta == null && dbTypeBox.selectedItem != null) {
                populatingFields = true
                try {
                    onSelectedDatabaseTypeChanged()
                } finally {
                    populatingFields = false
                }
            }
        }

        driverBox.addItemListener { event ->
            if (event.stateChange == ItemEvent.SELECTED) {
                onSelectedDriverChanged()
                if (mode == Mode.SELECTOR && !populatingFields && !isDataSourceLoading) {
                    currentFieldsModified = true
                    fireMutated()
                }
            }
        }

        if (mode == Mode.SELECTOR) {
            val docListener = object : DocumentAdapter() {
                override fun textChanged(e: DocumentEvent) {
                    refreshCompactSummary()
                    fireConnectionChanged()
                    if (!populatingFields && !isDataSourceLoading) {
                        currentFieldsModified = true
                        fireMutated()
                    }
                }
            }
            listOf(hostText, portText, dbNameText, oidText, userText, pwdText).forEach {
                it.document.addDocumentListener(docListener)
            }
        }

        testBtn.addActionListener { runTestConnection() }
    }

    private fun rebuildOverviewTableRows() {
        syncingOverviewSelection = true
        try {
            overviewTableModel.rowCount = 0
            for (meta in dsMetaMap.values) {
                val roles = buildList {
                    if (meta.isDesign) add("开发库")
                    if (meta.isBase) add("基准库")
                }.joinToString(" / ").ifEmpty { "普通库" }

                val pwdStatus = when {
                    !meta.isPasswordDecoded -> {
                        val hasCached = UapDataSourceCredentialStore.getSavedPassword(
                            projectContext,
                            resolveHomePath(),
                            meta.dataSourceName
                        ).isNotEmpty()
                        if (hasCached) "IDE 已记住" else "需手动输入"
                    }
                    meta.passwordDecodeTier == UapPasswordDecoder.Tier.PLAIN -> "明文"
                    else -> "已自动解密"
                }

                overviewTableModel.addRow(
                    arrayOf<Any?>(
                        meta.dataSourceName.orEmpty(),
                        roles,
                        meta.databaseType.orEmpty(),
                        meta.databaseUrl.orEmpty(),
                        meta.user.orEmpty(),
                        pwdStatus
                    )
                )
            }
            val selectedName = dbBox.selectedItem as? String
            if (!selectedName.isNullOrEmpty()) {
                syncOverviewTableSelection(selectedName)
            }
        } finally {
            syncingOverviewSelection = false
        }
    }

    private fun syncOverviewTableSelection(dsName: String) {
        if (mode != Mode.MANAGER) return
        syncingOverviewSelection = true
        try {
            for (row in 0 until overviewTableModel.rowCount) {
                if (overviewTableModel.getValueAt(row, 0)?.toString() == dsName) {
                    overviewTable.setRowSelectionInterval(row, row)
                    return
                }
            }
            overviewTable.clearSelection()
        } finally {
            syncingOverviewSelection = false
        }
    }

    private fun onSelectedDatabaseTypeChanged() {
        val selectedType = dbTypeBox.selectedItem as? String
        val driverInfo = if (!selectedType.isNullOrBlank()) dbDriverMap[selectedType] else null
        if (driverInfo != null) {
            DataSourceUtil.fillCombo(driverBox, driverInfo.database, this)
            onSelectedDriverChanged()
        } else {
            refreshCompactSummary()
            fireConnectionChanged()
        }
    }

    private fun onSelectedDriverChanged() {
        val selectedDriver = driverBox.selectedItem as? String
        val info = if (!selectedDriver.isNullOrBlank()) driverMap[selectedDriver] else null
        if (info != null) {
            val isJdbc = ToolUtils.isJDBCUrl(info.driverUrl)
            if (mode == Mode.SELECTOR) {
                hostText.isEnabled = isJdbc && !isDataSourceLoading
                portText.isEnabled = isJdbc && !isDataSourceLoading
            }
            DataSourceUtil.fillDBConnByInfo(this, info.driverUrl)
        }
        refreshCompactSummary()
        fireConnectionChanged()
    }

    private fun refreshCompactSummary() {
        if (mode != Mode.SELECTOR) return
        if (isDataSourceLoading) {
            compactSummaryLabel.foreground = UIUtil.getContextHelpForeground()
            compactSummaryLabel.text = "正在读取配置…"
            return
        }
        val meta = currMeta
        if (meta != null && !meta.isPasswordDecoded && String(pwdText.password).isEmpty()) {
            compactSummaryLabel.foreground = JBColor.ORANGE
            compactSummaryLabel.text = "未能自动解密密码，请展开下方参数手动输入"
            return
        }
        val dbType = (dbTypeBox.selectedItem as? String).orEmpty()
        val host = hostText.text.trim()
        val port = portText.text.trim()
        val dbName = dbNameText.text.trim()
        val summary = buildString {
            if (dbType.isNotEmpty()) append(dbType)
            if (host.isNotEmpty() || dbName.isNotEmpty()) {
                if (isNotEmpty()) append(" · ")
                if (host.isNotEmpty()) {
                    append(host)
                    if (port.isNotEmpty()) append(":$port")
                    if (dbName.isNotEmpty()) append("/$dbName")
                } else {
                    append(dbName)
                }
            }
        }
        compactSummaryLabel.foreground = UIUtil.getContextHelpForeground()
        compactSummaryLabel.text = summary
    }

    private fun fireConnectionChanged() {
        connectionChangeListeners.forEach { it.invoke() }
    }

    private fun fireMutated() {
        mutationListeners.forEach { it.invoke() }
    }

    private fun runTestConnection() {
        val settings: ConnectionSettings = try {
            DataSourceUtil.getConnectionSettings(this)
        } catch (e: BusinessException) {
            val msg = e.message ?: "数据源参数不完整"
            if (testBtn.isShowing) {
                UapNotifications.showInlineBalloon(testBtn, msg, MessageType.WARNING)
            } else {
                UapNotifications.warn(projectContext, "无法测试连接", msg)
            }
            return
        }

        UapBackgroundTasks.runModalSafe(
            project = projectContext,
            isDisposedCheck = { isHostDisposed },
            onUiPrepare = { testBtn.isEnabled = false },
            onUiRestore = { testBtn.isEnabled = !isDataSourceLoading },
            backgroundWork = {
                try {
                    ClassLoaderUtil.getUapJdbcClassLoader(settings.homePath).use { classLoader ->
                        DbUtil.getConnection(
                            classLoader,
                            settings.driverClass,
                            settings.jdbcUrl,
                            settings.user,
                            settings.password
                        ).use {
                            null
                        }
                    }
                } catch (e: Exception) {
                    e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                }
            },
            onSuccess = { failureReason ->
                if (failureReason == null) {
                    rememberPasswordIfFallback(settings)
                    if (testBtn.isShowing) {
                        UapNotifications.showInlineBalloon(testBtn, "数据源连接测试通过", MessageType.INFO)
                    } else {
                        UapNotifications.info(projectContext, "连接成功", "数据源连接测试通过")
                    }
                } else {
                    if (testBtn.isShowing) {
                        UapNotifications.showInlineBalloon(testBtn, "连接失败：$failureReason", MessageType.ERROR)
                    } else {
                        UapNotifications.error(projectContext, "连接失败", failureReason)
                    }
                }
            }
        )
    }

    /**
     * Persists the user-supplied password into [UapDataSourceCredentialStore] (`PasswordSafe`) when
     * `prop.xml` used an unrecognized custom encryption so subsequent sessions pre-fill seamlessly.
     */
    fun rememberPasswordIfFallback(settings: ConnectionSettings) {
        val dsName = settings.dataSourceName?.trim().orEmpty()
        if (!settings.passwordDecoded && dsName.isNotEmpty() && settings.password.isNotEmpty()) {
            UapDataSourceCredentialStore.setSavedPassword(
                project = projectContext,
                homePath = settings.homePath,
                dataSourceName = dsName,
                password = settings.password
            )
            refreshCompactSummary()
            if (mode == Mode.MANAGER) {
                rebuildOverviewTableRows()
            }
        }
    }

    // --- Public lifecycle & convenience methods ---

    fun reloadAsync() {
        DataSourceUtil.initDataSourceAsync(this)
    }

    @Throws(BusinessException::class)
    fun currentConnectionSettings(): ConnectionSettings = DataSourceUtil.getConnectionSettings(this)

    fun addConnectionChangeListener(listener: () -> Unit) {
        connectionChangeListeners.add(listener)
    }

    fun addMutationListener(listener: () -> Unit) {
        mutationListeners.add(listener)
    }

    private var pendingSelection: String? = null

    fun restoreSelection(name: String?) {
        if (name.isNullOrBlank()) return
        if (isDataSourceLoading) pendingSelection = name
        else if (name in dsMetaMap) dbBox.selectedItem = name
    }

    fun addLoadingStateListener(listener: (Boolean) -> Unit) {
        loadingStateListeners.add(listener)
    }

    fun addLoadStatusListener(listener: (String?, Boolean) -> Unit) {
        loadStatusListeners.add(listener)
    }

    // --- DataSourceViewHost implementation ---

    override val isHostDisposed: Boolean
        get() = disposedState.get()

    override val requirePropXmlFile: Boolean
        get() = mode == Mode.MANAGER

    override fun resolveHomePath(): String? = homePathSupplier()

    override fun getDatabaseDriverInfoMap(): MutableMap<String, DatabaseDriverInfo> = dbDriverMap

    override fun getDataSourceMetaMap(): LinkedHashMap<String, DataSourceMeta> = dsMetaMap

    override fun getDriverInfoMap(): MutableMap<String, DriverInfo> = driverMap

    fun setPasswordVisible(visible: Boolean) {
        if (togglePwdBtn.isSelected != visible) {
            togglePwdBtn.isSelected = visible
        }
        pwdText.echoChar = if (visible) 0.toChar() else defaultPwdEchoChar
        togglePwdBtn.toolTipText = if (visible) "隐藏明文密码" else "显示解密后的明文密码"
    }

    override fun beginDataSourceLoad(): Long {
        setPasswordVisible(false)
        loadedHome = null
        loadedXmlBytes = null
        if (mode == Mode.MANAGER) {
            overviewTableModel.rowCount = 0
        }
        return loadVersionCounter.incrementAndGet()
    }

    fun cancelPendingLoad() {
        beginDataSourceLoad()
        loadingState.set(false)
    }

    override fun markDataSourcesLoaded(homePath: String?, propXml: ByteArray?) {
        loadedHome = homePath
        loadedXmlBytes = propXml
        currentFieldsModified = false
        isDataSourceLoading = false
        restoreSelection(pendingSelection)
        pendingSelection = null
        if (mode == Mode.MANAGER) {
            rebuildOverviewTableRows()
        }
        refreshCompactSummary()
    }

    override fun getLoadedPropXml(): ByteArray? = loadedXmlBytes

    override fun isDataSourceLoadedFor(homePath: String?): Boolean =
        loadedHome != null && loadedHome == homePath

    override fun isCurrentDataSourceLoad(version: Long): Boolean =
        loadVersionCounter.get() == version

    override var isDataSourceLoading: Boolean
        get() = loadingState.get()
        set(value) {
            loadingState.set(value)
            loadingStateListeners.forEach { it(value) }
        }

    override fun setControlsEnabled(enabled: Boolean) {
        dbBox.isEnabled = enabled
        testBtn.isEnabled = enabled
        refreshBtn.isEnabled = enabled
        togglePwdBtn.isEnabled = enabled
        copyPwdBtn.isEnabled = enabled
        // Keep SysConfig launcher always clickable when not mid-load so users can initialize a fresh NC Home
        sysConfigBtn.isEnabled = enabled
        if (mode == Mode.SELECTOR) {
            listOf(
                dbTypeBox, driverBox,
                hostText, portText, dbNameText, oidText, userText, pwdText
            ).forEach { it.isEnabled = enabled }
        }
    }

    override fun reportDataSourceLoadStatus(message: String?, error: Boolean) {
        if (mode == Mode.SELECTOR && error && !message.isNullOrBlank()) {
            compactSummaryLabel.foreground = JBColor.RED
            compactSummaryLabel.text = message
        }
        loadStatusListeners.forEach { it(message, error) }
    }

    override fun databaseBox(): JComboBox<String> = dbBox
    override fun databaseTypeBox(): JComboBox<String> = dbTypeBox
    override fun driverBox(): JComboBox<String> = driverBox
    override fun hostField(): JTextField = hostText
    override fun portField(): JTextField = portText
    override fun databaseNameField(): JTextField = dbNameText
    override fun oidField(): JTextField = oidText
    override fun userField(): JTextField = userText
    override fun passwordField(): JTextField = pwdText
    override fun baseDataSourceCheckBox(): JCheckBox = baseChx
    override fun developmentDataSourceCheckBox(): JCheckBox = devChx

    override fun dispose() {
        if (disposedState.compareAndSet(false, true)) {
            loadVersionCounter.incrementAndGet()
            loadingState.set(false)
            connectionChangeListeners.clear()
            mutationListeners.clear()
            loadingStateListeners.clear()
            loadStatusListeners.clear()
        }
    }
}
