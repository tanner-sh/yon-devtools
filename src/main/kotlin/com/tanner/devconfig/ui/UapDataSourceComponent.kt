package com.tanner.devconfig.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.InputValidatorEx
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.ui.MessageType
import com.intellij.openapi.ui.Messages
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.RowLayout
import com.intellij.ui.dsl.builder.panel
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
import com.tanner.prop.entity.DataSourceMeta
import com.tanner.prop.entity.ToolUtils
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications
import java.awt.FlowLayout
import java.awt.event.ItemEvent
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTextField
import javax.swing.event.DocumentEvent

/**
 * Self-contained UAP datasource UI + state component.
 *
 * - [Mode.MANAGER]: Full read-write editor with role toggles, copy, delete, and prop.xml persistence.
 * - [Mode.SELECTOR]: Single-row compact selector with connection summary + on-demand collapsible override fields.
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
    val baseChx: JBCheckBox = JBCheckBox("基准库").apply { isEnabled = false }
    val devChx: JBCheckBox = JBCheckBox("开发库 (design)").apply { isEnabled = false }

    val testBtn: JButton = JButton("测试连接")
    val copyBtn: JButton = JButton("复制…")
    val delBtn: JButton = JButton("删除")
    val setDevBtn: JButton = JButton("设为开发库")
    val setBaseBtn: JButton = JButton("设为基准库")

    private val compactSummaryLabel = JBLabel("").apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.smallFont()
    }

    private val connectionChangeListeners = mutableListOf<() -> Unit>()
    private val mutationListeners = mutableListOf<() -> Unit>()
    private val loadingStateListeners = mutableListOf<(Boolean) -> Unit>()
    private val loadStatusListeners = mutableListOf<(String?, Boolean) -> Unit>()

    private var populatingFields = false
    private var currentFieldsModified = false

    val component: JPanel

    init {
        hostText.emptyText.text = "例如 127.0.0.1"
        portText.emptyText.text = "端口"
        dbNameText.emptyText.text = "数据库 / 实例名"
        oidText.emptyText.text = "两位字母，如 XX"
        userText.emptyText.text = "数据库用户名"

        component = when (mode) {
            Mode.MANAGER -> buildManagerPanel()
            Mode.SELECTOR -> buildCompactSelectorPanel()
        }

        installInternalListeners()
    }

    private fun buildManagerPanel(): JPanel {
        val topActions = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(testBtn)
            add(copyBtn)
            add(delBtn)
        }
        val roleActions = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(setDevBtn)
            add(setBaseBtn)
        }

        return panel {
            row("数据源：") {
                cell(dbBox).align(AlignX.FILL).resizableColumn()
                cell(topActions)
            }
            buildConnectionDetailRows(this)
            row("数据源角色：") {
                cell(devChx)
                cell(baseChx)
                cell(roleActions).align(AlignX.RIGHT).resizableColumn()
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
                cell(pwdText).align(AlignX.FILL).resizableColumn()
            }.layout(RowLayout.PARENT_GRID)
        }
    }

    private fun installInternalListeners() {
        dbBox.addItemListener { event ->
            if (event.stateChange == ItemEvent.SELECTED) {
                val dsName = dbBox.selectedItem as? String
                if (!isDataSourceLoading && !populatingFields && currentFieldsModified) {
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
                    if (!dsName.isNullOrBlank() && dsMetaMap.containsKey(dsName)) {
                        currMeta = dsMetaMap[dsName]
                        DataSourceUtil.fillDataSourceMeta(this)
                    }
                    currentFieldsModified = false
                } finally {
                    populatingFields = false
                }
                refreshCompactSummary()
                fireConnectionChanged()
            }
        }

        dbTypeBox.addItemListener { event ->
            if (event.stateChange == ItemEvent.SELECTED) {
                onSelectedDatabaseTypeChanged()
                if (!populatingFields && !isDataSourceLoading) {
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
                if (!populatingFields && !isDataSourceLoading) {
                    currentFieldsModified = true
                    fireMutated()
                }
            }
        }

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

        testBtn.addActionListener { runTestConnection() }

        if (mode == Mode.MANAGER) {
            copyBtn.addActionListener { runActionWithFeedback(copyBtn) { copyCurrentDataSource() } }
            delBtn.addActionListener { runActionWithFeedback(delBtn) { deleteCurrentDataSource() } }
            setDevBtn.addActionListener { runActionWithFeedback(setDevBtn) { promoteToDesignDataSource() } }
            setBaseBtn.addActionListener { runActionWithFeedback(setBaseBtn) { markAsBaseDataSource() } }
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
            hostText.isEnabled = isJdbc && !isDataSourceLoading
            portText.isEnabled = isJdbc && !isDataSourceLoading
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

    private fun runActionWithFeedback(anchor: JComponent, block: () -> Unit) {
        try {
            block()
        } catch (e: BusinessException) {
            val msg = e.message ?: "操作失败"
            if (anchor.isShowing) {
                UapNotifications.showInlineBalloon(anchor, msg, MessageType.ERROR)
            } else {
                UapNotifications.error(projectContext, "数据源操作失败", msg)
            }
        }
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

        UapBackgroundTasks.run(
            project = projectContext,
            title = "正在测试数据源连接…",
            cancellable = true,
            isDisposedCheck = { isHostDisposed },
            onUiPrepare = { testBtn.isEnabled = false },
            onUiRestore = { testBtn.isEnabled = !isDataSourceLoading },
            backgroundWork = { indicator ->
                indicator.isIndeterminate = true
                try {
                    ClassLoaderUtil.getUapJdbcClassLoader(settings.homePath()).use { classLoader ->
                        DbUtil.getConnection(
                            classLoader,
                            settings.driverClass(),
                            settings.jdbcUrl(),
                            settings.user(),
                            settings.password()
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

    @Throws(BusinessException::class)
    private fun copyCurrentDataSource() {
        DataSourceUtil.ensureDataSourceLoaded(this)
        val current = currMeta ?: throw BusinessException("请先选择要复制的数据源")
        var suggestedName = "${current.dataSourceName}_copy"
        var suffix = 2
        while (dsMetaMap.containsKey(suggestedName)) {
            suggestedName = "${current.dataSourceName}_copy${suffix++}"
        }

        val newName = Messages.showInputDialog(
            component,
            "请输入新数据源名称：",
            "复制数据源",
            null,
            suggestedName,
            object : InputValidatorEx {
                override fun getErrorText(inputString: String?): String? {
                    val trimmed = inputString?.trim().orEmpty()
                    return when {
                        trimmed.isEmpty() -> "数据源名称不能为空"
                        !trimmed.matches(Regex("[A-Za-z0-9_.-]+")) -> "仅支持字母、数字、下划线、点或短横线"
                        dsMetaMap.containsKey(trimmed) -> "数据源名称已存在"
                        else -> null
                    }
                }

                override fun checkInput(inputString: String?): Boolean = getErrorText(inputString) == null
                override fun canClose(inputString: String?): Boolean = checkInput(inputString)
            }
        )?.trim().orEmpty()

        if (newName.isEmpty()) return
        copyDataSourceInMemory(newName)
        UapNotifications.showInlineBalloon(copyBtn, "已复制数据源：$newName（点击应用后保存）", MessageType.INFO)
    }

    @Throws(BusinessException::class)
    fun copyDataSourceInMemory(newName: String) {
        DataSourceUtil.ensureDataSourceLoaded(this)
        val current = currMeta ?: throw BusinessException("请先选择要复制的数据源")
        DataSourceUtil.syncCurrDataSourceValue(this)
        val newMeta = (current.clone() as DataSourceMeta).apply {
            isBase = false
            dataSourceName = newName
        }
        dsMetaMap[newName] = newMeta
        populatingFields = true
        try {
            dbBox.addItem(newName)
            dbBox.selectedItem = newName
            currMeta = newMeta
            DataSourceUtil.fillDataSourceMeta(this)
            currentFieldsModified = false
        } finally {
            populatingFields = false
        }
        refreshCompactSummary()
        fireConnectionChanged()
        fireMutated()
    }

    @Throws(BusinessException::class)
    private fun deleteCurrentDataSource() {
        DataSourceUtil.ensureDataSourceLoaded(this)
        val current = currMeta ?: throw BusinessException("请先选择数据源")
        val dsName = current.dataSourceName
        if (dsName == "design") {
            UapNotifications.showInlineBalloon(delBtn, "开发数据源 (design) 不能删除", MessageType.WARNING)
            return
        }
        val count = dbBox.itemCount
        if (count <= 1) {
            UapNotifications.showInlineBalloon(delBtn, "至少需要保留一个数据源，无法删除", MessageType.WARNING)
            return
        }
        val confirmed = MessageDialogBuilder.yesNo(
            "删除数据源",
            "确定要移除数据源 \"$dsName\" 吗？点击“应用”或“确定”后将正式写入 prop.xml。"
        ).yesText("移除").noText("取消").asWarning().ask(component)
        if (!confirmed) return

        removeDataSourceInMemory(dsName)
        UapNotifications.showInlineBalloon(delBtn, "已移除数据源：$dsName（点击应用后保存）", MessageType.INFO)
    }

    @Throws(BusinessException::class)
    fun removeDataSourceInMemory(dsName: String) {
        DataSourceUtil.ensureDataSourceLoaded(this)
        if (dsName == "design") {
            throw BusinessException("开发数据源 (design) 不能删除")
        }
        val count = dbBox.itemCount
        if (count <= 1) {
            throw BusinessException("至少需要保留一个数据源")
        }
        var nextIndex = dbBox.selectedIndex
        if (nextIndex == count - 1) {
            nextIndex -= 1
        }
        currentFieldsModified = false
        dsMetaMap.remove(dsName)
        dbBox.removeItem(dsName)
        if (nextIndex >= 0 && nextIndex < dbBox.itemCount) {
            dbBox.selectedIndex = nextIndex
        }
        fireMutated()
    }

    @Throws(BusinessException::class)
    private fun promoteToDesignDataSource() {
        DataSourceUtil.ensureDataSourceLoaded(this)
        val dsName = dbBox.selectedItem as? String
        if (dbBox.selectedIndex < 0 || dsName.isNullOrBlank()) return
        if (dsName == "design") {
            UapNotifications.showInlineBalloon(setDevBtn, "当前已经是开发数据源 (design)", MessageType.INFO)
            return
        }
        promoteSelectedToDesignInMemory()
        UapNotifications.showInlineBalloon(setDevBtn, "已将 \"$dsName\" 同步至开发库 design（点击应用后保存）", MessageType.INFO)
    }

    @Throws(BusinessException::class)
    fun promoteSelectedToDesignInMemory() {
        DataSourceUtil.ensureDataSourceLoaded(this)
        val dsName = dbBox.selectedItem as? String
        if (dbBox.selectedIndex < 0 || dsName.isNullOrBlank() || dsName == "design") return
        DataSourceUtil.syncCurrDataSourceValue(this)
        val source = dsMetaMap[dsName] ?: return
        val cloned = (source.clone() as DataSourceMeta).apply {
            dataSourceName = "design"
            isBase = false
        }
        val hadDesign = dsMetaMap.containsKey("design")
        dsMetaMap["design"] = cloned
        currentFieldsModified = false
        populatingFields = true
        try {
            if (!hadDesign) {
                dbBox.insertItemAt("design", 0)
            }
            dbBox.selectedItem = "design"
            currMeta = cloned
            DataSourceUtil.fillDataSourceMeta(this)
        } finally {
            populatingFields = false
        }
        refreshCompactSummary()
        fireConnectionChanged()
        fireMutated()
    }

    @Throws(BusinessException::class)
    private fun markAsBaseDataSource() {
        DataSourceUtil.ensureDataSourceLoaded(this)
        val current = currMeta ?: throw BusinessException("请先选择数据源")
        if (current.isDesign) {
            UapNotifications.showInlineBalloon(setBaseBtn, "开发数据源 (design) 不能设为基准库", MessageType.WARNING)
            return
        }
        markSelectedAsBaseInMemory()
        UapNotifications.showInlineBalloon(setBaseBtn, "已将 \"${current.dataSourceName}\" 设为基准库（点击应用后保存）", MessageType.INFO)
    }

    @Throws(BusinessException::class)
    fun markSelectedAsBaseInMemory() {
        DataSourceUtil.ensureDataSourceLoaded(this)
        val current = currMeta ?: throw BusinessException("请先选择数据源")
        if (current.isDesign) {
            throw BusinessException("开发数据源 (design) 不能设为基准库")
        }
        dsMetaMap.values.forEach { meta -> meta.isBase = (meta === current) }
        baseChx.isSelected = true
        devChx.isSelected = false
        fireMutated()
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

    override fun beginDataSourceLoad(): Long {
        loadedHome = null
        loadedXmlBytes = null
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
        listOf(
            dbBox, dbTypeBox, driverBox,
            hostText, portText, dbNameText, oidText, userText, pwdText,
            testBtn, copyBtn, delBtn, setDevBtn, setBaseBtn
        ).forEach { it.isEnabled = enabled }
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
