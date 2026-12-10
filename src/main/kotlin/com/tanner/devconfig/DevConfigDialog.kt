package com.tanner.devconfig

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.TitledSeparator
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.tanner.abs.AbstractDataSourceDialog
import com.tanner.base.BusinessException
import com.tanner.base.UapProjectEnvironment
import com.tanner.base.UapUtil
import com.tanner.debug.util.CreatApplicationConfigurationUtil
import com.tanner.devconfig.action.button.ApplyAction
import com.tanner.devconfig.action.button.OKAction
import com.tanner.devconfig.action.button.SetLibraryAction
import com.tanner.devconfig.action.button.datasource.CopyDataSourceAction
import com.tanner.devconfig.action.button.datasource.DeleteDataSourceAction
import com.tanner.devconfig.action.button.datasource.SetBaseDataSourceAction
import com.tanner.devconfig.action.button.datasource.SetDevDataSourceAction
import com.tanner.devconfig.action.button.datasource.TestConnectionAction
import com.tanner.devconfig.action.button.module.CancelAllAction
import com.tanner.devconfig.action.button.module.DefaultModuleAction
import com.tanner.devconfig.action.button.module.SelAllAction
import com.tanner.devconfig.action.item.DBBoxListener
import com.tanner.devconfig.action.item.DBTypeBoxListener
import com.tanner.devconfig.action.item.DriverBoxListener
import com.tanner.devconfig.action.listenner.ConfigTabbedChangeListener
import com.tanner.devconfig.ui.DataSourcePanel
import com.tanner.devconfig.util.DataSourceUtil
import com.tanner.devconfig.util.TableModelUtil
import com.tanner.library.action.LibrariesUtil
import com.tanner.ui.TableUiSupport
import com.tanner.ui.UapNotifications
import java.awt.BorderLayout
import java.awt.event.ActionEvent
import java.io.File
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.Timer
import javax.swing.event.DocumentEvent

class DevConfigDialog @JvmOverloads constructor(
    project: Project?,
    private val embeddedInSettings: Boolean = false
) : AbstractDataSourceDialog(project) {

    private val homeBrowseField = TextFieldWithBrowseButton()
    private val homeStatusLabel = JBLabel("请选择有效的 NC Home 目录").apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.smallFont()
    }
    private val tabbedPane = JBTabbedPane()
    private val setLibBtn = JButton("同步类路径")
    private val testBtn = JButton("测试连接")
    private val setDevBtn = JButton("设为开发库")
    private val setBaseBtn = JButton("设为基准库")
    private val copyBtn = JButton("复制…")
    private val delBtn = JButton("删除")

    private val mustTable = JBTable()
    private val selTable = JBTable()
    private val dataSourcePanel = DataSourcePanel(this, true)
    private val moduleListener = ConfigTabbedChangeListener(this)
    private val homeReloadTimer: Timer
    private val rootPanel: JPanel
    private var applyDialogAction: Action? = null

    var isLibFlag: Boolean = false
    private var suppressModifyTracking = false
    private var dirtyFlag = false

    init {
        homeReloadTimer = Timer(400) {
            DataSourceUtil.initDataSourceAsync(this)
            if (tabIndex == 1) {
                moduleListener.reloadModules()
            }
        }.apply {
            isRepeats = false
        }

        rootPanel = buildUi()
        registerComponents()
        title = "UAP 集成配置"
        isResizable = true
        init()
        initListeners()
        initPath()
    }

    private fun buildUi(): JPanel {
        (homeBrowseField.textField as? JBTextField)?.emptyText?.text = "选择本地 NC Home / NCC Home 根目录"
        homeBrowseField.addActionListener {
            val envHome = UapProjectEnvironment.getInstance(projectContext)?.uapHomePath
            val initialPath = homeBrowseField.text.ifBlank { envHome ?: projectContext?.basePath.orEmpty() }
            val descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor()
                .withTitle("选择 NC Home 目录")
            val initialVf = LocalFileSystem.getInstance().findFileByIoFile(File(initialPath))
            val selected = FileChooser.chooseFile(descriptor, projectContext, initialVf)
            if (selected != null) {
                homeBrowseField.text = FileUtil.toSystemDependentName(selected.path)
            }
        }

        dataSourcePanel.dataSourceActions.apply {
            add(testBtn)
            add(copyBtn)
            add(delBtn)
        }
        dataSourcePanel.roleActions.apply {
            add(setDevBtn)
            add(setBaseBtn)
        }

        val datasourceTab = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(8, 4, 4, 4)
            add(dataSourcePanel.panel, BorderLayout.NORTH)
        }

        mustTable.model = TableModelUtil.getMustModel(this)
        selTable.model = TableModelUtil.getSelModel(this)
        TableUiSupport.configureNativeTable(mustTable, "配置 NC Home 后加载必选模块", 52, 56, 260)
        TableUiSupport.configureNativeTable(selTable, "配置 NC Home 后加载启动模块", 52, 56, 260)

        val mustToolbar = TableUiSupport.createInlineActionToolbar(
            mustTable,
            TableUiSupport.simpleAction("恢复默认", "恢复系统预置必选模块", AllIcons.Actions.Rollback) {
                DefaultModuleAction(this, TableModelUtil.MODULE_TYPE_MUST)
                    .actionPerformed(ActionEvent(mustTable, ActionEvent.ACTION_PERFORMED, "default"))
            },
            TableUiSupport.selectAllAction {
                SelAllAction(this, TableModelUtil.MODULE_TYPE_MUST)
                    .actionPerformed(ActionEvent(mustTable, ActionEvent.ACTION_PERFORMED, "selectAll"))
            },
            TableUiSupport.unselectAllAction {
                CancelAllAction(this, TableModelUtil.MODULE_TYPE_MUST)
                    .actionPerformed(ActionEvent(mustTable, ActionEvent.ACTION_PERFORMED, "unselectAll"))
            }
        )

        val selToolbar = TableUiSupport.createInlineActionToolbar(
            selTable,
            TableUiSupport.simpleAction("同步必选", "按左侧必选模块勾选启动项", AllIcons.Actions.Diff) {
                DefaultModuleAction(this, TableModelUtil.MODULE_TYPE_SEL)
                    .actionPerformed(ActionEvent(selTable, ActionEvent.ACTION_PERFORMED, "syncMust"))
            },
            TableUiSupport.selectAllAction {
                SelAllAction(this, TableModelUtil.MODULE_TYPE_SEL)
                    .actionPerformed(ActionEvent(selTable, ActionEvent.ACTION_PERFORMED, "selectAll"))
            },
            TableUiSupport.unselectAllAction {
                CancelAllAction(this, TableModelUtil.MODULE_TYPE_SEL)
                    .actionPerformed(ActionEvent(selTable, ActionEvent.ACTION_PERFORMED, "unselectAll"))
            },
            TableUiSupport.simpleAction("刷新", "重新扫描 modules 目录", AllIcons.Actions.Refresh) {
                moduleListener.reloadModules()
            }
        )

        val mustPanel = createModuleTableCard("必选模块", mustTable, mustToolbar)
        val selPanel = createModuleTableCard("启动模块（输入字符可直接检索）", selTable, selToolbar)

        val moduleSplitter = OnePixelSplitter(false, 0.48f).apply {
            firstComponent = mustPanel
            secondComponent = selPanel
            border = JBUI.Borders.emptyTop(6)
        }

        tabbedPane.addTab("数据源配置", AllIcons.Nodes.DataTables, datasourceTab)
        tabbedPane.addTab("启动模块", AllIcons.Nodes.ModuleGroup, moduleSplitter)

        return panel {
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
    }

    private fun createModuleTableCard(title: String, table: JBTable, toolbar: JComponent): JPanel {
        return JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            border = JBUI.Borders.empty(0, 4)
            val header = JPanel(BorderLayout()).apply {
                add(TitledSeparator(title), BorderLayout.CENTER)
                add(toolbar, BorderLayout.EAST)
            }
            add(header, BorderLayout.NORTH)
            add(JBScrollPane(table), BorderLayout.CENTER)
        }
    }

    private fun registerComponents() {
        addComponent("homeText", homeBrowseField.textField)
        addComponent("tabbedPane", tabbedPane)
        addComponent("moduleTab", tabbedPane)
        addComponent("testBtn", testBtn)
        addComponent("setDevBtn", setDevBtn)
        addComponent("setBaseBtn", setBaseBtn)
        addComponent("copyBtn", copyBtn)
        addComponent("delBtn", delBtn)
        addComponent("mustTable", mustTable)
        addComponent("selTable", selTable)
        addComponent("setLibBtn", setLibBtn)
    }

    private fun initPath() {
        suppressModifyTracking = true
        try {
            val environment = UapProjectEnvironment.getInstance(projectContext)
            if (environment != null) {
                homeBrowseField.text = environment.uapHomePath.orEmpty()
            }
            dirtyFlag = false
        } finally {
            suppressModifyTracking = false
        }
        DataSourceUtil.initDataSourceAsync(this)
    }

    private fun initListeners() {
        tabbedPane.addChangeListener(moduleListener)
        setLibBtn.addActionListener(SetLibraryAction(this))
        testBtn.addActionListener(TestConnectionAction(this))
        setDevBtn.addActionListener(SetDevDataSourceAction(this))
        setBaseBtn.addActionListener(SetBaseDataSourceAction(this))
        copyBtn.addActionListener(CopyDataSourceAction(this))
        delBtn.addActionListener(DeleteDataSourceAction(this))
        dataSourcePanel.dbBox.addItemListener(DBBoxListener(this))
        dataSourcePanel.dbTypeBox.addItemListener(DBTypeBoxListener(this))
        dataSourcePanel.driverBox.addItemListener(DriverBoxListener(this))

        homeBrowseField.textField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(event: DocumentEvent) {
                beginDataSourceLoad()
                moduleListener.invalidate()
                isLibFlag = false
                markDirtyIfInteractive()
                homeReloadTimer.restart()
            }
        })

        val fieldDirtyListener = object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                markDirtyIfInteractive()
            }
        }
        listOf(
            dataSourcePanel.hostText,
            dataSourcePanel.portText,
            dataSourcePanel.dbNameText,
            dataSourcePanel.oidText,
            dataSourcePanel.userText,
            dataSourcePanel.pwdText
        ).forEach { it.document.addDocumentListener(fieldDirtyListener) }

        listOf(dataSourcePanel.dbTypeBox, dataSourcePanel.driverBox).forEach { combo ->
            combo.addItemListener { markDirtyIfInteractive() }
        }

        mustTable.model.addTableModelListener { markDirtyIfInteractive() }
        selTable.model.addTableModelListener { markDirtyIfInteractive() }
    }

    private fun markDirtyIfInteractive() {
        if (!suppressModifyTracking && !isDataSourceLoading) {
            dirtyFlag = true
        }
    }

    override fun onDataSourceLoadingChanged(loading: Boolean) {
        isOKActionEnabled = !loading
        applyDialogAction?.isEnabled = !loading
        if (!loading) {
            dirtyFlag = isHomePathChanged()
        }
    }

    override fun onDataSourceLoadStatus(message: String?, error: Boolean) {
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

    private fun isHomePathChanged(): Boolean {
        val savedHome = UapProjectEnvironment.getInstance(projectContext)?.uapHomePath.orEmpty()
        return homeBrowseField.text.trim() != savedHome.trim()
    }

    // --- Embedded IDE Settings (Configurable) lifecycle support ---

    fun embeddedComponent(): JComponent = rootPanel

    fun isSettingsModified(): Boolean = !isDataSourceLoading && (dirtyFlag || isHomePathChanged())

    @Throws(ConfigurationException::class)
    fun applySettingsFromConfigurable() {
        val homePath = homeBrowseField.text.trim()
        if (homePath.isEmpty()) {
            dirtyFlag = false
            return
        }
        try {
            DataSourceUtil.ensureDataSourceLoaded(this)
            val homeChanged = isHomePathChanged()
            DataSourceUtil.saveDesignDataSourceMeta(this)

            val environment = UapProjectEnvironment.getInstance(projectContext)
            if (environment != null) {
                environment.uapHomePath = homePath
                environment.uapVersion = UapUtil.getUapVersion(homePath)
            }

            if (homeChanged && !isLibFlag) {
                val syncLibs = MessageDialogBuilder.yesNo(
                    "同步项目类路径",
                    "检测到 NC Home 已变更，是否立即重新扫描并更新项目 UAP 类路径？"
                ).yesText("立即更新").noText("稍后手动更新").ask(rootPanel)
                if (syncLibs) {
                    LibrariesUtil.setLibrariesWithProgress(projectContext, homePath)
                    isLibFlag = true
                }
                CreatApplicationConfigurationUtil.update(projectContext)
            }

            if (isModulesInitialized) {
                TableModelUtil.saveModuleConfig(this)
            }
            dirtyFlag = false
            UapNotifications.info(projectContext, "UAP 配置已保存", "NC Home 与数据源配置已应用")
        } catch (e: BusinessException) {
            throw ConfigurationException(e.message ?: "保存 UAP 配置失败")
        }
    }

    fun resetSettingsFromConfigurable() {
        initPath()
        if (tabIndex == 1) {
            moduleListener.reloadModules()
        } else {
            moduleListener.invalidate()
        }
    }

    // --- DialogWrapper overrides & backwards-compatible Java API ---

    override fun doOKAction() {
        OKAction(this).actionPerformed(ActionEvent(this, ActionEvent.ACTION_PERFORMED, "ok"))
    }

    override fun createActions(): Array<Action> {
        okAction.putValue(Action.NAME, "确定")
        cancelAction.putValue(Action.NAME, "取消")
        val applyAction = object : AbstractAction("应用") {
            override fun actionPerformed(event: ActionEvent) {
                ApplyAction(this@DevConfigDialog).actionPerformed(event)
            }
        }
        applyDialogAction = applyAction
        return arrayOf(okAction, applyAction, cancelAction)
    }

    override fun getDimensionServiceKey(): String = "uap.dev.config.dialog.v3"

    override fun getPreferredFocusedComponent(): JComponent = homeBrowseField.textField

    val tabIndex: Int
        get() = tabbedPane.selectedIndex

    fun homeField(): JTextField = homeBrowseField.textField

    fun requiredModulesTable(): JTable = mustTable

    fun selectedModulesTable(): JTable = selTable

    fun tabs(): JTabbedPane = tabbedPane

    val isModulesInitialized: Boolean
        get() = moduleListener.isInitialized

    override fun dispose() {
        homeReloadTimer.stop()
        super.dispose()
    }

    override fun createCenterPanel(): JComponent = rootPanel
}
