package com.tanner.devconfig

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.ui.MessageType
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.tanner.base.BusinessException
import com.tanner.base.ModuleFileUtil
import com.tanner.base.UapProjectEnvironment
import com.tanner.base.UapUtil
import com.tanner.debug.util.CreatApplicationConfigurationUtil
import com.tanner.devconfig.ui.UapDataSourceComponent
import com.tanner.devconfig.util.TableModelUtil
import com.tanner.library.action.LibrariesUtil
import com.tanner.ui.CheckableTablePanel
import com.tanner.ui.TableUiSupport
import com.tanner.ui.UapNotifications
import com.tanner.ui.UapUiComponents
import java.awt.BorderLayout
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.Timer
import javax.swing.event.DocumentEvent

/**
 * Pure, container-agnostic UAP project configuration panel.
 * Can be mounted directly inside IDE Settings ([UapDevConfigurable]) or a standalone [DevConfigDialog].
 */
class UapDevConfigPanel(
    val project: Project?,
    embeddedInSettings: Boolean = true
) : Disposable {

    val homeBrowseField: TextFieldWithBrowseButton = UapUiComponents.createDirectoryBrowseField(
        project = project,
        chooserTitle = "选择 NC Home 目录",
        emptyText = "选择本地 NC Home / NCC Home 根目录",
        fallbackPathSupplier = { UapProjectEnvironment.getInstance(project)?.uapHomePath }
    )

    private val homeStatusLabel = JBLabel("请选择有效的 NC Home 目录").apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.smallFont()
    }

    val setLibBtn = JButton("同步类路径")
    val tabbedPane = JBTabbedPane()

    val dataSourceComponent = UapDataSourceComponent(
        projectContext = project,
        mode = UapDataSourceComponent.Mode.MANAGER,
        homePathSupplier = { homeBrowseField.text.trim() }
    )

    val mustTablePanel = CheckableTablePanel(
        model = TableModelUtil.createMustModel(),
        checkColumnIndex = 1,
        emptyText = "配置 NC Home 后加载必选模块",
        columnWidths = intArrayOf(52, 56, 260),
        leadingActions = listOf(
            TableUiSupport.simpleAction("恢复默认", "恢复系统预置必选模块", AllIcons.Actions.Rollback) {
                resetMustModulesToDefault()
            }
        )
    )

    val selTablePanel = CheckableTablePanel(
        model = TableModelUtil.createSelModel(),
        checkColumnIndex = 1,
        emptyText = "配置 NC Home 后加载启动模块",
        columnWidths = intArrayOf(52, 56, 260),
        leadingActions = listOf(
            TableUiSupport.simpleAction("同步必选", "仅勾选左侧必选模块作为启动项", AllIcons.Actions.Diff) {
                syncSelectedFromMustModules()
            }
        ),
        trailingActions = listOf(
            TableUiSupport.simpleAction("刷新", "重新扫描 modules 目录", AllIcons.Actions.Refresh) {
                loadModulesAsync(force = true)
            }
        )
    )

    enum class SaveOutcome {
        NO_OP,
        CLEARED_HOME,
        SAVED
    }

    val component: JPanel
    var isLibSynced: Boolean = false

    private val disposed = AtomicBoolean(false)
    private val moduleLoading = AtomicBoolean(false)
    private val moduleReloadRequested = AtomicBoolean(false)
    private val moduleLoadVersion = AtomicLong(0)
    @Volatile
    var isModulesInitialized: Boolean = false
        private set

    private var suppressModifyTracking = false
    private var dataSourceDirty = false
    private var modulesDirty = false
    private var savedMustSnapshot: Map<String, Boolean>? = null
    private var savedStartSnapshot: Map<String, Boolean>? = null
    private var savedLibrarySnapshot: LibrariesUtil.LibraryRootsSnapshot? = null
    private var manualSyncedUnsavedHome: String? = null

    private val homeReloadTimer = Timer(400) {
        dataSourceComponent.reloadAsync()
        if (tabbedPane.selectedIndex == 1) {
            loadModulesAsync(force = true)
        }
    }.apply {
        isRepeats = false
    }

    init {
        val datasourceTab = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(8, 4, 4, 4)
            add(dataSourceComponent.component, BorderLayout.CENTER)
        }

        val moduleSplitter = OnePixelSplitter(false, 0.48f).apply {
            firstComponent = mustTablePanel.createTitledCard("必选模块")
            secondComponent = selTablePanel.createTitledCard("启动模块（输入字符可直接检索）")
            border = JBUI.Borders.emptyTop(6)
        }

        tabbedPane.addTab("数据源配置", AllIcons.Nodes.DataTables, datasourceTab)
        tabbedPane.addTab("启动模块", AllIcons.Nodes.ModuleGroup, moduleSplitter)

        component = panel {
            group("NC Home 环境") {
                row("主目录：") {
                    cell(homeBrowseField).align(AlignX.FILL).resizableColumn()
                    cell(setLibBtn)
                }
                row("") {
                    cell(homeStatusLabel)
                }
            }
            row {
                cell(tabbedPane).align(Align.FILL).resizableColumn()
            }.resizableRow()
        }.apply {
            border = if (embeddedInSettings) JBUI.Borders.empty() else JBUI.Borders.empty(6)
            preferredSize = JBUI.size(860, 580)
        }

        installListeners()
        reset()
    }

    private fun installListeners() {
        tabbedPane.addChangeListener {
            if (tabbedPane.selectedIndex == 1) {
                loadModulesAsync(force = false)
            }
        }

        setLibBtn.addActionListener {
            try {
                val homePath = homeBrowseField.text.trim()
                if (savedLibrarySnapshot == null) {
                    savedLibrarySnapshot = LibrariesUtil.snapshotProjectLibraries(project)
                }
                LibrariesUtil.setLibrariesWithProgress(project, homePath)
                isLibSynced = true
                manualSyncedUnsavedHome = if (isHomePathChanged()) homePath else null
                if (setLibBtn.isShowing) {
                    UapNotifications.showInlineBalloon(setLibBtn, "项目 UAP 类路径已同步完成", MessageType.INFO)
                } else {
                    UapNotifications.info(project, "类路径配置完成", "项目 UAP 类路径已同步更新")
                }
            } catch (e: BusinessException) {
                val msg = e.message ?: "设置类路径失败"
                if (setLibBtn.isShowing) {
                    UapNotifications.showInlineBalloon(setLibBtn, msg, MessageType.ERROR)
                } else {
                    UapNotifications.error(project, "设置类路径失败", msg)
                }
            }
        }

        homeBrowseField.textField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(event: DocumentEvent) {
                dataSourceComponent.cancelPendingLoad()
                invalidateModules()
                isLibSynced = false
                if (homeBrowseField.text.isBlank()) {
                    homeReloadTimer.stop()
                    dataSourceComponent.reloadAsync()
                } else {
                    homeReloadTimer.restart()
                }
            }
        })

        dataSourceComponent.addMutationListener { markDataSourceDirtyIfInteractive() }
        dataSourceComponent.addLoadingStateListener { loading ->
            if (!loading) {
                dataSourceDirty = false
            }
        }
        dataSourceComponent.addLoadStatusListener { message, error ->
            updateHomeStatus(message, error)
        }

        mustTablePanel.addCheckStateListener { _, _ -> markModulesDirtyIfInteractive() }
        selTablePanel.addCheckStateListener { _, _ -> markModulesDirtyIfInteractive() }
    }

    private fun markDataSourceDirtyIfInteractive() {
        if (!suppressModifyTracking && !dataSourceComponent.isDataSourceLoading) {
            dataSourceDirty = true
        }
    }

    private fun markModulesDirtyIfInteractive() {
        if (suppressModifyTracking) {
            return
        }
        val mustSnap = savedMustSnapshot
        val startSnap = savedStartSnapshot
        modulesDirty = if (mustSnap != null && startSnap != null && isModulesInitialized) {
            TableModelUtil.snapshotTableSelections(mustTablePanel.model) != mustSnap ||
                TableModelUtil.snapshotTableSelections(selTablePanel.model) != startSnap
        } else {
            true
        }
    }

    private fun updateHomeStatus(message: String?, error: Boolean) {
        if (message.isNullOrBlank()) {
            homeStatusLabel.text = ""
            return
        }
        if (error) {
            homeStatusLabel.foreground = JBColor.RED
            homeStatusLabel.text = message
        } else {
            homeStatusLabel.foreground = UIUtil.getContextHelpForeground()
            val homePath = homeBrowseField.text.trim()
            val detectedVersion = if (homePath.isNotEmpty() && File(homePath).isDirectory) {
                UapUtil.getUapVersion(homePath)?.takeIf { it.isNotBlank() }
            } else {
                null
            }
            homeStatusLabel.text = if (detectedVersion != null) {
                "识别版本：$detectedVersion  |  $message"
            } else {
                message
            }
        }
    }

    private fun resetMustModulesToDefault() {
        val defaultSet = ModuleFileUtil.getMustMoudleSet()
        val model = mustTablePanel.model
        for (row in 0 until model.rowCount) {
            val moduleName = model.getValueAt(row, 2)?.toString()
            model.setValueAt(defaultSet.contains(moduleName), row, 1)
        }
    }

    private fun syncSelectedFromMustModules() {
        val mustModel = mustTablePanel.model
        val mustChecked = HashSet<String>()
        for (row in 0 until mustModel.rowCount) {
            if (mustModel.getValueAt(row, 1) == true) {
                mustModel.getValueAt(row, 2)?.toString()?.let { mustChecked.add(it) }
            }
        }
        val selModel = selTablePanel.model
        for (row in 0 until selModel.rowCount) {
            val moduleName = selModel.getValueAt(row, 2)?.toString()
            selModel.setValueAt(mustChecked.contains(moduleName), row, 1)
        }
    }

    fun invalidateModules() {
        isModulesInitialized = false
        modulesDirty = false
        savedMustSnapshot = null
        savedStartSnapshot = null
        moduleLoadVersion.incrementAndGet()
    }

    fun loadModulesAsync(force: Boolean) {
        if (!force && isModulesInitialized) {
            return
        }
        if (!moduleLoading.compareAndSet(false, true)) {
            moduleReloadRequested.set(true)
            moduleLoadVersion.incrementAndGet()
            return
        }
        val version = moduleLoadVersion.incrementAndGet()
        val env = UapProjectEnvironment.getInstance(project)
        val homePath = homeBrowseField.text.trim()
        if (env == null || homePath.isEmpty()) {
            moduleLoading.set(false)
            mustTablePanel.setBusy(false)
            selTablePanel.setBusy(false)
            return
        }
        mustTablePanel.setBusy(true)
        selTablePanel.setBusy(true)
        val preserveUnapplied = isModulesInitialized
        val currentMustSelections = if (preserveUnapplied) {
            TableModelUtil.snapshotTableSelections(mustTablePanel.model)
        } else {
            emptyMap()
        }
        val currentStartSelections = if (preserveUnapplied) {
            TableModelUtil.snapshotTableSelections(selTablePanel.model)
        } else {
            emptyMap()
        }
        val mustModules = env.must_modules
        val excludedModules = env.ex_modules

        ApplicationManager.getApplication().executeOnPooledThread {
            var result: TableModelUtil.ModuleTableData? = null
            var failure: Exception? = null
            try {
                val freshData = TableModelUtil.loadModuleData(homePath, mustModules, excludedModules)
                result = if (preserveUnapplied) {
                    TableModelUtil.mergeUnappliedSelections(freshData, currentMustSelections, currentStartSelections)
                } else {
                    freshData
                }
            } catch (e: Exception) {
                failure = e
            }
            ApplicationManager.getApplication().invokeLater({
                try {
                    if (disposed.get() || moduleLoadVersion.get() != version) {
                        return@invokeLater
                    }
                    if (failure != null) {
                        UapNotifications.error(project, "加载模块列表失败", failure.message ?: "扫描异常")
                        return@invokeLater
                    }
                    if (result != null) {
                        suppressModifyTracking = true
                        try {
                            mustTablePanel.replaceRows(result.mustRows)
                            selTablePanel.replaceRows(result.selectedRows)
                        } finally {
                            suppressModifyTracking = false
                        }
                        if (!preserveUnapplied) {
                            savedMustSnapshot = TableModelUtil.snapshotTableSelections(mustTablePanel.model)
                            savedStartSnapshot = TableModelUtil.snapshotTableSelections(selTablePanel.model)
                            modulesDirty = false
                        }
                        isModulesInitialized = true
                    }
                } finally {
                    moduleLoading.set(false)
                    mustTablePanel.setBusy(false)
                    selTablePanel.setBusy(false)
                    if (!disposed.get() && moduleReloadRequested.getAndSet(false)) {
                        loadModulesAsync(force = true)
                    }
                }
            }, ModalityState.any())
        }
    }

    fun isHomePathChanged(): Boolean {
        val savedHome = UapProjectEnvironment.getInstance(project)?.uapHomePath.orEmpty()
        return homeBrowseField.text.trim() != savedHome.trim()
    }

    fun isModified(): Boolean =
        isHomePathChanged() || modulesDirty || (!dataSourceComponent.isDataSourceLoading && dataSourceDirty)

    fun reset() {
        restoreUnsavedManualLibrarySyncIfNeeded()
        invalidateModules()
        suppressModifyTracking = true
        try {
            val environment = UapProjectEnvironment.getInstance(project)
            homeBrowseField.text = environment?.uapHomePath.orEmpty()
            mustTablePanel.clearRows()
            selTablePanel.clearRows()
            dataSourceDirty = false
            modulesDirty = false
            isLibSynced = false
            manualSyncedUnsavedHome = null
            savedLibrarySnapshot = LibrariesUtil.snapshotProjectLibraries(project)
        } finally {
            suppressModifyTracking = false
        }
        dataSourceComponent.reloadAsync()
        if (tabbedPane.selectedIndex == 1) {
            loadModulesAsync(force = true)
        }
    }

    private fun restoreUnsavedManualLibrarySyncIfNeeded() {
        val unsavedHome = manualSyncedUnsavedHome
        val snapshot = savedLibrarySnapshot
        val currentSavedHome = UapProjectEnvironment.getInstance(project)?.uapHomePath.orEmpty().trim()
        if (unsavedHome != null && unsavedHome != currentSavedHome && snapshot != null) {
            LibrariesUtil.restoreProjectLibraries(project, snapshot)
            manualSyncedUnsavedHome = null
            isLibSynced = false
        }
    }

    @Throws(BusinessException::class)
    fun saveCurrentTab() {
        if (tabbedPane.selectedIndex == 0) {
            saveHomeBindingOnly()
        } else if (tabbedPane.selectedIndex == 1) {
            if (!isModulesInitialized) {
                throw BusinessException("模块尚未加载完成")
            }
            TableModelUtil.saveModuleConfig(project, mustTablePanel.model, selTablePanel.model)
            savedMustSnapshot = TableModelUtil.snapshotTableSelections(mustTablePanel.model)
            savedStartSnapshot = TableModelUtil.snapshotTableSelections(selTablePanel.model)
            modulesDirty = false
        }
    }

    @Throws(BusinessException::class)
    private fun saveHomeBindingOnly(): SaveOutcome {
        val homePath = homeBrowseField.text.trim()
        if (homePath.isEmpty()) {
            return clearHomeBinding()
        }
        val homeDir = File(homePath)
        if (!homeDir.isDirectory) {
            throw BusinessException("NC Home 目录不存在：$homePath")
        }
        val homeChanged = isHomePathChanged()
        val environment = UapProjectEnvironment.getInstance(project)
        val prevHome = environment?.uapHomePath
        val prevVersion = environment?.uapVersion
        val rollbackLibSnapshot = if (homeChanged) {
            savedLibrarySnapshot ?: LibrariesUtil.snapshotProjectLibraries(project)
        } else {
            null
        }
        if (environment != null) {
            environment.uapHomePath = homePath
            environment.uapVersion = UapUtil.getUapVersion(homePath).orEmpty()
        }
        try {
            syncClasspathAndRunConfigsIfHomeChanged(homeChanged, homePath)
        } catch (t: Throwable) {
            if (environment != null) {
                environment.uapHomePath = prevHome.orEmpty()
                environment.uapVersion = prevVersion.orEmpty()
            }
            if (homeChanged && rollbackLibSnapshot != null) {
                LibrariesUtil.restoreProjectLibraries(project, rollbackLibSnapshot)
                isLibSynced = false
                manualSyncedUnsavedHome = null
            }
            throw t
        }
        if (homeChanged) {
            manualSyncedUnsavedHome = null
            savedLibrarySnapshot = LibrariesUtil.snapshotProjectLibraries(project)
        }
        dataSourceDirty = false
        return SaveOutcome.SAVED
    }

    private fun clearHomeBinding(): SaveOutcome {
        val environment = UapProjectEnvironment.getInstance(project)
        val hadSavedHome = if (environment != null && !environment.uapHomePath.isNullOrBlank()) {
            environment.uapHomePath = ""
            environment.uapVersion = ""
            true
        } else {
            false
        }
        dataSourceComponent.beginDataSourceLoad()
        suppressModifyTracking = true
        try {
            mustTablePanel.clearRows()
            selTablePanel.clearRows()
        } finally {
            suppressModifyTracking = false
        }
        invalidateModules()
        isLibSynced = false
        dataSourceDirty = false
        modulesDirty = false
        return if (hadSavedHome) SaveOutcome.CLEARED_HOME else SaveOutcome.NO_OP
    }

    /**
     * Handles post-Home-change synchronization:
     * 1. Prompts for project classpath rescan ONLY when the user has not already manually synced libraries.
     * 2. Independently refreshes managed UAP Run Configurations whenever [homeChanged] is `true`, even if
     *    libraries were synced manually prior to saving, so working directory & `nc.server.location` never stay stale.
     */
    @Throws(BusinessException::class)
    private fun syncClasspathAndRunConfigsIfHomeChanged(homeChanged: Boolean, homePath: String) {
        if (!homeChanged) {
            return
        }
        if (!isLibSynced) {
            val syncLibs = MessageDialogBuilder.yesNo(
                "同步项目类路径",
                "检测到 NC Home 已变更，是否立即重新扫描并更新项目 UAP 类路径？"
            ).yesText("立即更新").noText("稍后手动更新").ask(component)
            if (syncLibs) {
                LibrariesUtil.setLibrariesWithProgress(project, homePath)
                isLibSynced = true
            }
        }
        CreatApplicationConfigurationUtil.update(project)
    }

    @Throws(BusinessException::class)
    fun saveAll(): SaveOutcome {
        val homePath = homeBrowseField.text.trim()
        if (homePath.isEmpty()) {
            return clearHomeBinding()
        }
        val homeDir = File(homePath)
        if (!homeDir.isDirectory) {
            throw BusinessException("NC Home 目录不存在：$homePath")
        }

        val homeChanged = isHomePathChanged()
        val environment = UapProjectEnvironment.getInstance(project)
        val prevHome = environment?.uapHomePath
        val prevVersion = environment?.uapVersion
        val rollbackLibSnapshot = if (homeChanged) {
            savedLibrarySnapshot ?: LibrariesUtil.snapshotProjectLibraries(project)
        } else {
            null
        }
        if (environment != null) {
            environment.uapHomePath = homePath
            environment.uapVersion = UapUtil.getUapVersion(homePath).orEmpty()
        }

        try {
            syncClasspathAndRunConfigsIfHomeChanged(homeChanged, homePath)
        } catch (t: Throwable) {
            if (environment != null) {
                environment.uapHomePath = prevHome.orEmpty()
                environment.uapVersion = prevVersion.orEmpty()
            }
            if (homeChanged && rollbackLibSnapshot != null) {
                LibrariesUtil.restoreProjectLibraries(project, rollbackLibSnapshot)
                isLibSynced = false
                manualSyncedUnsavedHome = null
            }
            throw t
        }
        if (homeChanged) {
            manualSyncedUnsavedHome = null
            savedLibrarySnapshot = LibrariesUtil.snapshotProjectLibraries(project)
        }

        if (isModulesInitialized) {
            TableModelUtil.saveModuleConfig(project, mustTablePanel.model, selTablePanel.model)
            savedMustSnapshot = TableModelUtil.snapshotTableSelections(mustTablePanel.model)
            savedStartSnapshot = TableModelUtil.snapshotTableSelections(selTablePanel.model)
            modulesDirty = false
        }
        dataSourceDirty = false
        return SaveOutcome.SAVED
    }

    @Throws(ConfigurationException::class)
    fun applyFromConfigurable() {
        try {
            when (saveAll()) {
                SaveOutcome.SAVED ->
                    UapNotifications.info(project, "UAP 配置已保存", "NC Home 与启动模块配置已应用")
                SaveOutcome.CLEARED_HOME ->
                    UapNotifications.info(project, "UAP 配置已清空", "已解除当前项目的 NC Home 绑定")
                SaveOutcome.NO_OP -> Unit
            }
        } catch (e: BusinessException) {
            throw ConfigurationException(e.message ?: "保存 UAP 配置失败")
        }
    }

    fun homeField(): JTextField = homeBrowseField.textField
    fun requiredModulesTable(): JTable = mustTablePanel.table
    fun selectedModulesTable(): JTable = selTablePanel.table
    fun tabs(): JTabbedPane = tabbedPane
    fun preferredFocusedComponent(): JComponent = homeBrowseField.textField

    override fun dispose() {
        if (disposed.compareAndSet(false, true)) {
            restoreUnsavedManualLibrarySyncIfNeeded()
            homeReloadTimer.stop()
            moduleLoadVersion.incrementAndGet()
            dataSourceComponent.dispose()
        }
    }
}
