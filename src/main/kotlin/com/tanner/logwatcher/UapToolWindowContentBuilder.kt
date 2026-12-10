package com.tanner.logwatcher

import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.icons.AllIcons
import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBLabel
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.tanner.base.UapProjectEnvironment
import com.tanner.devconfig.UapDevConfigurable
import com.tanner.langsearch.LangSearchPanel
import com.tanner.ui.UapNotifications
import java.awt.BorderLayout
import java.nio.file.Paths
import javax.swing.JPanel
import javax.swing.Timer

object UapToolWindowContentBuilder {

    const val TOOL_WINDOW_ID: String = "UAP Dev"
    const val TAB_LOG_WATCHER: String = "日志监控"
    const val TAB_LANG_SEARCH: String = "多语检索"
    private val LANG_PANEL_KEY: Key<LangSearchPanel> = Key.create("uap.dev.lang.search.panel")

    @JvmStatic
    fun activateLangSearchTab(project: Project?) {
        if (project == null || project.isDisposed) {
            return
        }
        val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) ?: return
        toolWindow.activate({
            val contentManager = toolWindow.contentManager
            val langContent = contentManager.findContent(TAB_LANG_SEARCH)
            if (langContent != null) {
                contentManager.setSelectedContent(langContent, true)
                langContent.getUserData(LANG_PANEL_KEY)?.focusSearchInput()
            }
        }, true)
    }

    @JvmStatic
    fun populate(project: Project, toolWindow: ToolWindow) {
        val contentFactory = ContentFactory.getInstance()

        // Tab 1: Native SimpleToolWindowPanel with vertical left action rail for Log Watcher
        val consoleView = TextConsoleBuilderFactory.getInstance().createBuilder(project).console
        val logWatcherService = LogWatcherService().apply {
            setConsoleView(consoleView)
        }

        val statusLabel = JBLabel("等待配置 NC Home").apply {
            foreground = UIUtil.getContextHelpForeground()
            font = JBUI.Fonts.smallFont()
            border = JBUI.Borders.empty(3, 8)
        }

        val logToolPanel = SimpleToolWindowPanel(false, true)
        val actionGroup = DefaultActionGroup().apply {
            add(object : AnAction("刷新监控", "重新扫描 NC Home/nclogs 目录", AllIcons.Actions.Refresh) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                override fun actionPerformed(e: AnActionEvent) {
                    startWatcher(project, logWatcherService, statusLabel)
                }
            })
            add(object : ToggleAction("暂停输出", "暂停或恢复控制台实时日志刷新", AllIcons.Actions.Pause) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                override fun isSelected(e: AnActionEvent): Boolean = logWatcherService.isPaused
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    logWatcherService.isPaused = state
                    updateStatusText(logWatcherService, statusLabel)
                }
            })
            add(object : AnAction("清空输出", "清空当前日志控制台内容", AllIcons.Actions.GC) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                override fun actionPerformed(e: AnActionEvent) {
                    consoleView.clear()
                }
            })
            addSeparator()
            add(object : AnAction("打开日志目录", "在文件系统中显示 nclogs 目录", AllIcons.Actions.MenuOpen) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                override fun actionPerformed(e: AnActionEvent) {
                    val home = UapProjectEnvironment.getInstance(project)?.uapHomePath.orEmpty()
                    if (home.isBlank()) {
                        UapNotifications.notifyMissingNcHome(project)
                        return
                    }
                    val dir = Paths.get(home, "nclogs").toFile()
                    if (dir.isDirectory) {
                        RevealFileAction.openDirectory(dir)
                    } else {
                        UapNotifications.warn(project, "日志目录尚未生成", dir.path)
                    }
                }
            })
            add(object : AnAction("UAP 配置…", "打开 UAP Dev 项目配置", AllIcons.General.Settings) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                override fun actionPerformed(e: AnActionEvent) {
                    ShowSettingsUtil.getInstance().showSettingsDialog(project, UapDevConfigurable::class.java)
                }
            })
        }

        val actionToolbar = ActionManager.getInstance()
            .createActionToolbar(ActionPlaces.TOOLWINDOW_TOOLBAR_BAR, actionGroup, false)
        actionToolbar.targetComponent = consoleView.component
        logToolPanel.toolbar = actionToolbar.component

        val consoleContainer = JPanel(BorderLayout()).apply {
            add(consoleView.component, BorderLayout.CENTER)
            add(statusLabel, BorderLayout.SOUTH)
        }
        logToolPanel.setContent(consoleContainer)

        val logContent = contentFactory.createContent(logToolPanel, TAB_LOG_WATCHER, false)
        toolWindow.contentManager.addContent(logContent)
        Disposer.register(logContent, consoleView)
        Disposer.register(logContent, logWatcherService)

        val statusTimer = Timer(1000) {
            updateStatusText(logWatcherService, statusLabel)
        }.apply {
            start()
        }
        Disposer.register(logContent, Disposable { statusTimer.stop() })
        startWatcher(project, logWatcherService, statusLabel)

        // Tab 2: Docked non-modal Language Search Panel
        val langSearchPanel = LangSearchPanel(project)
        val langContent = contentFactory.createContent(langSearchPanel, TAB_LANG_SEARCH, false)
        langContent.putUserData(LANG_PANEL_KEY, langSearchPanel)
        Disposer.register(langContent, langSearchPanel)
        toolWindow.contentManager.addContent(langContent)
    }

    private fun updateStatusText(service: LogWatcherService, statusLabel: JBLabel) {
        val watchedDir = statusLabel.toolTipText ?: return
        val pauseTag = if (service.isPaused) "（已暂停刷新）" else ""
        statusLabel.text = "监控目录：$watchedDir  |  活跃日志文件：${service.watchedFileCount()} $pauseTag"
    }

    private fun startWatcher(
        project: Project,
        logWatcherService: LogWatcherService,
        statusLabel: JBLabel
    ) {
        val env = UapProjectEnvironment.getInstance(project)
        if (env == null) {
            logWatcherService.stopWatching()
            statusLabel.text = "请先打开项目"
            statusLabel.toolTipText = null
            return
        }
        val uapHomePath = env.uapHomePath
        if (uapHomePath.isNullOrBlank()) {
            logWatcherService.stopWatching()
            statusLabel.text = "未配置 NC Home（点击左侧齿轮图标可配置）"
            statusLabel.toolTipText = null
            logWatcherService.appendLog("提示：尚未配置 NC Home，点击左侧设置图标配置后即可自动监控 nclogs。")
            return
        }
        val logDirPath = Paths.get(uapHomePath, "nclogs")
        statusLabel.toolTipText = logDirPath.toString()
        statusLabel.text = "正在扫描日志目录：$logDirPath …"
        logWatcherService.restartWatching(logDirPath)
    }
}
