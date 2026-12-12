package com.tanner.logwatcher

import com.intellij.execution.filters.ExceptionFilters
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
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.ui.components.JBLabel
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.tanner.base.UapProjectEnvironment
import com.tanner.base.YonProjectStackDetector
import com.tanner.bip.config.BipDevConfigurable
import com.tanner.bip.config.BipProjectDetector
import com.tanner.bip.config.BipProjectSettings
import com.tanner.devconfig.UapDevConfigurable
import com.tanner.langsearch.LangSearchPanel
import com.tanner.ui.UapNotifications
import java.awt.BorderLayout
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JPanel
import javax.swing.Timer

object UapToolWindowContentBuilder {

    const val TOOL_WINDOW_ID: String = "Yon DevTools"
    const val TAB_LOG_WATCHER: String = "日志监控"
    const val TAB_LANG_SEARCH: String = "多语检索"
    private val LANG_PANEL_KEY: Key<LangSearchPanel> = Key.create("yon.devtools.lang.search.panel")
    private val SWITCH_TO_YMS_LOG_KEY: Key<() -> Unit> = Key.create("yon.devtools.log.switch.yms")

    enum class LogWatchTarget(val displayLabel: String) {
        NC_HOME("NC Home (nclogs)"),
        YMS_HOME("YonBIP YMS (logs)")
    }

    @JvmStatic
    fun activateYmsLogWatcherTab(project: Project?) {
        if (project == null || project.isDisposed) {
            return
        }
        val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) ?: return
        val contentManager = toolWindow.contentManager
        val logContent = contentManager.findContent(TAB_LOG_WATCHER)
        logContent?.getUserData(SWITCH_TO_YMS_LOG_KEY)?.invoke()
    }

    @JvmStatic
    @JvmOverloads
    fun activateLangSearchTab(project: Project?, query: String? = null) {
        if (project == null || project.isDisposed) {
            return
        }
        val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) ?: return
        toolWindow.activate({
            val langContent = ensureLangSearchContent(project, toolWindow)
            toolWindow.contentManager.setSelectedContent(langContent, true)
            langContent.getUserData(LANG_PANEL_KEY)?.apply {
                if (!query.isNullOrBlank()) {
                    searchField.text = query
                    triggerSearch()
                }
                focusSearchInput()
            }
        }, true)
    }

    @JvmStatic
    fun populate(project: Project, toolWindow: ToolWindow) {
        val contentFactory = ContentFactory.getInstance()

        // Tab 1: Native SimpleToolWindowPanel with vertical left action rail for Log Watcher
        val consoleBuilder = TextConsoleBuilderFactory.getInstance().createBuilder(project)
        ExceptionFilters.getFilters(GlobalSearchScope.allScope(project)).forEach { consoleBuilder.addFilter(it) }
        val consoleView = consoleBuilder.console
        val controls = LogControls(project, consoleView)
        val logWatcherService = LogWatcherService().apply {
            outputSink = controls::print
            setConsoleView(consoleView)
        }

        val initialTarget = detectInitialLogTarget(project)
        val activeTargetRef = AtomicReference(initialTarget)

        val statusLabel = JBLabel("等待配置日志源").apply {
            foreground = UIUtil.getContextHelpForeground()
            font = JBUI.Fonts.smallFont()
            border = JBUI.Borders.empty(3, 8)
        }

        val logSourcePopup = DefaultActionGroup("切换日志源", true).apply {
            templatePresentation.icon = AllIcons.Actions.SwapPanels
            templatePresentation.description = "在经典 NC Home 日志与 YonBIP 旗舰版 YMS 日志之间切换"
            add(object : ToggleAction("NC Home 日志 (nclogs / GB2312)", "监控 NC Home/nclogs 下的 nc-log.log", null) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                override fun isSelected(e: AnActionEvent): Boolean = activeTargetRef.get() == LogWatchTarget.NC_HOME
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    if (state && activeTargetRef.getAndSet(LogWatchTarget.NC_HOME) != LogWatchTarget.NC_HOME) {
                        controls.clear()
                        startWatcher(project, logWatcherService, statusLabel, LogWatchTarget.NC_HOME)
                    }
                }
            })
            add(object : ToggleAction("YonBIP 旗舰版 YMS 日志 (logs / UTF-8)", "监控本地 YMS Home/logs 下的所有 *.log", null) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                override fun isSelected(e: AnActionEvent): Boolean = activeTargetRef.get() == LogWatchTarget.YMS_HOME
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    if (state && activeTargetRef.getAndSet(LogWatchTarget.YMS_HOME) != LogWatchTarget.YMS_HOME) {
                        controls.clear()
                        startWatcher(project, logWatcherService, statusLabel, LogWatchTarget.YMS_HOME)
                    }
                }
            })
        }

        val logToolPanel = SimpleToolWindowPanel(false, true)
        val actionGroup = DefaultActionGroup().apply {
            add(object : AnAction("刷新监控", "重新扫描当前选中的日志目录", AllIcons.Actions.Refresh) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                override fun actionPerformed(e: AnActionEvent) {
                    startWatcher(project, logWatcherService, statusLabel, activeTargetRef.get())
                }
            })
            add(logSourcePopup)
            add(object : ToggleAction("暂停输出", "暂停或恢复控制台实时日志刷新", AllIcons.Actions.Pause) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                override fun isSelected(e: AnActionEvent): Boolean = logWatcherService.isPaused
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    logWatcherService.isPaused = state
                    updateStatusText(logWatcherService, statusLabel, activeTargetRef.get())
                }
            })
            add(object : AnAction("清空输出", "清空当前日志控制台内容", AllIcons.Actions.GC) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                override fun actionPerformed(e: AnActionEvent) {
                    controls.clear()
                }
            })
            addSeparator()
            add(object : AnAction("打开日志目录", "在文件系统中打开当前监控的日志目录", AllIcons.Actions.MenuOpen) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                override fun actionPerformed(e: AnActionEvent) {
                    if (activeTargetRef.get() == LogWatchTarget.YMS_HOME) {
                        val ymsLogsDir = BipProjectSettings.getInstance(project)
                            .effectiveYmsHome(project).resolve("logs").toFile()
                        if (ymsLogsDir.isDirectory) {
                            RevealFileAction.openDirectory(ymsLogsDir)
                        } else {
                            UapNotifications.warn(project, "YMS 日志目录尚未生成", ymsLogsDir.path)
                        }
                        return
                    }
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
            add(object : AnAction("环境配置…", "打开对应环境的项目配置页", AllIcons.General.Settings) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                override fun actionPerformed(e: AnActionEvent) {
                    val configurableClass = if (activeTargetRef.get() == LogWatchTarget.YMS_HOME) {
                        BipDevConfigurable::class.java
                    } else {
                        UapDevConfigurable::class.java
                    }
                    ShowSettingsUtil.getInstance().showSettingsDialog(project, configurableClass)
                }
            })
        }

        val actionToolbar = ActionManager.getInstance()
            .createActionToolbar(ActionPlaces.TOOLWINDOW_TOOLBAR_BAR, actionGroup, false)
        actionToolbar.targetComponent = consoleView.component
        logToolPanel.toolbar = actionToolbar.component

        val consoleContainer = JPanel(BorderLayout()).apply {
            add(controls.panel, BorderLayout.NORTH)
            add(consoleView.component, BorderLayout.CENTER)
            add(statusLabel, BorderLayout.SOUTH)
        }
        logToolPanel.setContent(consoleContainer)

        val logContent = contentFactory.createContent(logToolPanel, TAB_LOG_WATCHER, false)
        logContent.putUserData(SWITCH_TO_YMS_LOG_KEY) {
            if (activeTargetRef.getAndSet(LogWatchTarget.YMS_HOME) != LogWatchTarget.YMS_HOME) {
                controls.clear()
            }
            startWatcher(project, logWatcherService, statusLabel, LogWatchTarget.YMS_HOME)
        }
        toolWindow.contentManager.addContent(logContent)
        Disposer.register(logContent, controls)
        Disposer.register(logContent, consoleView)
        Disposer.register(logContent, logWatcherService)

        val statusTimer = Timer(1000) {
            updateStatusText(logWatcherService, statusLabel, activeTargetRef.get())
        }.apply {
            start()
        }
        Disposer.register(logContent, Disposable { statusTimer.stop() })
        startWatcher(project, logWatcherService, statusLabel, initialTarget)

        // Tab 2: Docked non-modal UAP Language Search Panel (omitted by default in pure YonBIP Flagship projects,
        // and mounted automatically for UAP/dual-stack projects or on explicit action invocation)
        if (YonProjectStackDetector.detectStack(project) != YonProjectStackDetector.ProjectStack.YONBIP_FLAGSHIP) {
            ensureLangSearchContent(project, toolWindow)
        }
    }

    private fun ensureLangSearchContent(
        project: Project,
        toolWindow: ToolWindow
    ): com.intellij.ui.content.Content {
        val contentManager = toolWindow.contentManager
        contentManager.findContent(TAB_LANG_SEARCH)?.let { return it }
        val langSearchPanel = LangSearchPanel(project)
        val langContent = ContentFactory.getInstance().createContent(langSearchPanel, TAB_LANG_SEARCH, false)
        langContent.putUserData(LANG_PANEL_KEY, langSearchPanel)
        Disposer.register(langContent, langSearchPanel)
        contentManager.addContent(langContent)
        return langContent
    }

    private fun detectInitialLogTarget(project: Project): LogWatchTarget {
        val saved = com.tanner.ui.UiPrefs(project, "logs")["target"]
        LogWatchTarget.entries.firstOrNull { it.name == saved }?.let { return it }
        val ncHome = UapProjectEnvironment.getInstance(project)?.uapHomePath.orEmpty()
        if (ncHome.isNotBlank()) {
            return LogWatchTarget.NC_HOME
        }
        return if (BipProjectDetector.isFlagshipProject(project)) {
            LogWatchTarget.YMS_HOME
        } else {
            LogWatchTarget.NC_HOME
        }
    }

    private fun updateStatusText(
        service: LogWatcherService,
        statusLabel: JBLabel,
        target: LogWatchTarget
    ) {
        val watchedDir = statusLabel.toolTipText ?: return
        val pauseTag = if (service.isPaused) "（已暂停刷新）" else ""
        statusLabel.text = "[${target.displayLabel}] 监控目录：$watchedDir  |  活跃日志文件：${service.watchedFileCount()} $pauseTag"
    }

    private fun startWatcher(
        project: Project,
        logWatcherService: LogWatcherService,
        statusLabel: JBLabel,
        target: LogWatchTarget
    ) {
        com.tanner.ui.UiPrefs(project, "logs")["target"] = target.name
        if (target == LogWatchTarget.YMS_HOME) {
            val ymsLogsDir = BipProjectSettings.getInstance(project).effectiveYmsHome(project).resolve("logs")
            statusLabel.toolTipText = ymsLogsDir.toString()
            statusLabel.text = "[${target.displayLabel}] 正在监控日志目录：$ymsLogsDir …"
            logWatcherService.restartWatching(
                ymsLogsDir,
                LogWatcherService.YMS_LOG_CHARSET,
                LogWatcherService.YMS_LOG_FILE_FILTER
            )
            return
        }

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
            statusLabel.text = "未配置 NC Home（点击左侧切换图标可切至 YMS 日志，或点齿轮配置 NC Home）"
            statusLabel.toolTipText = null
            logWatcherService.appendLog("提示：尚未配置 NC Home；若是 YonBIP 旗舰版工程，可点击左侧切换按钮切至 YMS 日志监控。")
            return
        }
        val logDirPath = Paths.get(uapHomePath, "nclogs")
        statusLabel.toolTipText = logDirPath.toString()
        statusLabel.text = "[${target.displayLabel}] 正在扫描日志目录：$logDirPath …"
        logWatcherService.restartWatching(logDirPath)
    }
}
