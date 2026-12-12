package com.tanner.ui

import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Key
import com.intellij.openapi.wm.CustomStatusBarWidget
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.tanner.base.ClassLoaderUtil
import com.tanner.base.DbUtil
import com.tanner.base.UapHomeProfileDetector
import com.tanner.base.UapProjectEnvironment
import com.tanner.base.YonDevToolsPaths
import com.tanner.base.YonProjectStackDetector
import com.tanner.bip.config.BipProjectSdkHelper
import com.tanner.bip.config.BipProjectSettings
import com.tanner.bip.deps.BipFrontendDepsService
import com.tanner.bip.yms.YmsConfigSyncService
import com.tanner.prop.xml.PropXml
import java.awt.BorderLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.*

class EnvironmentWidgetFactory : StatusBarWidgetFactory {
    override fun getId() = "YonDevTools.Environment"
    override fun getDisplayName() = "Yon DevTools 环境"
    override fun createWidget(project: Project) = EnvironmentWidget(project)
}

class EnvironmentWidget(private val project: Project) : CustomStatusBarWidget {
    private val label = JBLabel("Yon · 检测中").apply {
        border = JBUI.Borders.empty(0, 5)
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val group = DefaultActionGroup()
                val manager = ActionManager.getInstance()
                for (id in listOf("dev.openuaphome", "dev.sync.project", "dev.bip.yms.launch",
                    "dev.health", "dev.config", "dev.bip.config")) {
                    manager.getAction(id)?.let { group.add(it) }
                }
                group.add(object : DumbAwareAction("刷新环境状态") {
                    override fun actionPerformed(e: AnActionEvent) = refresh()
                })
                JBPopupFactory.getInstance().createActionGroupPopup(
                    project.name, group, com.intellij.ide.DataManager.getInstance().getDataContext(e.component),
                    JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, true
                ).show(RelativePoint(e))
            }
        })
    }
    private var version = 0
    private var disposed = false
    override fun ID() = "YonDevTools.Environment"
    override fun getComponent() = label
    override fun install(statusBar: StatusBar) {
        project.putUserData(KEY, this)
        refresh()
    }
    override fun dispose() {
        disposed = true
        if (project.getUserData(KEY) === this) project.putUserData(KEY, null)
    }

    fun refresh() {
        val current = ++version
        UapBackgroundTasks.runModalSafe(project, isDisposedCheck = { disposed || current != version },
            backgroundWork = { EnvironmentCheck.local(project) },
            onSuccess = { status ->
                val (state, text, detail) = status
                label.text = "● $text"
                label.foreground = when (state) {
                    State.OK -> JBColor(0x227A46, 0x70C591)
                    State.WARNING -> JBColor(0x966000, 0xE8AD4A)
                    State.ERROR -> JBColor.RED
                    State.NONE -> JBColor.GRAY
                }
                label.toolTipText = "$detail · 点击打开环境操作"
            }, onFailure = {
                label.text = "Yon · 检测失败"
                label.toolTipText = "请检查项目配置"
            })
    }

    companion object {
        val KEY = Key.create<EnvironmentWidget>("yon.environment.widget")
    }
}

internal enum class State { NONE, OK, WARNING, ERROR }
internal data class EnvironmentStatus(val state: State, val text: String, val detail: String)
internal data class CheckRow(val title: String, val ok: Boolean, val action: String? = null)

internal object EnvironmentCheck {
    private fun synced(env: UapProjectEnvironment): Boolean {
        val normalized = Path.of(env.uapHomePath).toAbsolutePath().normalize()
        val web = env.activeWebApp.ifBlank { UapHomeProfileDetector.detect(normalized).resolveActiveWebAppName("") }
        return normalized.toString() == env.lastSyncedHomePath && web == env.lastSyncedWebApp &&
            env.lastSyncedZeroMutationMode == "true"
    }

    fun local(project: Project): EnvironmentStatus {
        val uap = UapProjectEnvironment.getInstance(project)
        val bip = BipProjectSettings.getInstance(project)
        val home = uap?.uapHomePath.orEmpty()
        val hasBip = bip.state.workbenchUrl.isNotBlank() || bip.state.ymsHomePath.isNotBlank()
        val labels = mutableListOf<String>()
        val details = mutableListOf<String>()
        var state = State.OK
        if (home.isNotBlank() && uap != null) {
            labels += listOf("UAP", uap.uapVersion, uap.activeWebApp).filter { it.isNotBlank() }.joinToString(" · ")
            val valid = runCatching { Files.isDirectory(Path.of(home)) }.getOrDefault(false)
            val synced = valid && synced(uap)
            if (!valid) state = State.ERROR else if (!synced) state = State.WARNING
            details += "$home · " + when {
                !valid -> "Home 失效"
                !synced -> "类路径待同步"
                else -> "类路径已同步"
            }
        }
        if (hasBip) {
            labels += "YonBIP · ${bip.state.envCode.ifBlank { "dev" }}"
            val ready = bip.state.workbenchUrl.isNotBlank() && bip.state.accessKey.isNotBlank() &&
                runCatching { Files.isDirectory(bip.effectiveYmsHome(project).resolve("config")) }.getOrDefault(false)
            if (!ready && state != State.ERROR) state = State.WARNING
            details += if (ready) "YMS 本地配置已就绪" else "YMS 配置待检查"
        }
        if (labels.isEmpty()) return EnvironmentStatus(State.NONE, "Yon · 未配置", "尚未配置开发环境")
        return EnvironmentStatus(state, labels.joinToString(" / "), details.joinToString(" · "))
    }

    fun inspect(project: Project, connections: Boolean): List<CheckRow> = buildList {
        val uap = UapProjectEnvironment.getInstance(project)
        val home = uap?.uapHomePath.orEmpty()
        val bip = BipProjectSettings.getInstance(project)
        val root = project.basePath?.let(Path::of)
        val stack = ReadAction.compute<YonProjectStackDetector.ProjectStack, RuntimeException> {
            YonProjectStackDetector.detectStack(project)
        }
        fun check(title: String, action: String?, test: () -> Boolean) {
            val ok = try { test() } catch (e: com.intellij.openapi.progress.ProcessCanceledException) {
                throw e
            } catch (_: Exception) { false }
            add(CheckRow(title, ok, if (ok) null else action))
        }
        val jdk = ReadAction.compute<Int?, RuntimeException> { BipProjectSdkHelper.getProjectSdkFeature(project) }
        val needs17 = root != null && BipProjectSdkHelper.detectProjectRequiresJdk17Plus(root)
        check("项目 JDK ${jdk ?: "未设置"}" + if (needs17) "（需要 17+）" else "", "ProjectStructure") {
            jdk != null && (!needs17 || jdk >= 17)
        }
        if (stack != YonProjectStackDetector.ProjectStack.YONBIP_FLAGSHIP) {
            check("NC Home · ${uap?.uapVersion.orEmpty()}", "dev.config") {
                home.isNotBlank() && Files.isDirectory(Path.of(home))
            }
            if (home.isNotBlank() && uap != null) {
                check("WebApp · ${uap.activeWebApp.ifBlank { "自动识别" }}", "dev.config") {
                    val profile = UapHomeProfileDetector.detect(home) ?: return@check false
                    if (uap.activeWebApp.isBlank()) profile.resolveActiveWebApp(null) != null || profile.webApps.isEmpty()
                    else profile.webApps.any { it.name == uap.activeWebApp }
                }
                check("类路径同步状态", "dev.sync.project") {
                    synced(uap)
                }
                check("数据源 prop.xml", "dev.config") { Files.isRegularFile(Path.of(home, "ierp/bin/prop.xml")) }
                if (connections) check("数据库连接（design 或首个数据源）", "dev.config") {
                    val ds = PropXml().getDSMetaWithDesign(Path.of(home, "ierp/bin/prop.xml").toString(), home)
                        .firstOrNull() ?: return@check false
                    if (!ds.isPasswordDecoded || ds.databaseUrl.isNullOrBlank()) return@check false
                    ClassLoaderUtil.getUapJdbcClassLoader(home).use { loader ->
                        DbUtil.getConnection(loader, ds.driverClassName, ds.databaseUrl, ds.user, ds.password.orEmpty())
                            .use { !it.isClosed }
                    }
                }
            }
        }
        if (stack != YonProjectStackDetector.ProjectStack.UAP_CLASSIC) {
            check("工作台地址", "dev.bip.config") { bip.effectiveWorkbenchOrigin().isNotBlank() }
            check("工作台 AK / SK", "dev.bip.config") { bip.isPlatformConfigured(project) }
            check("Maven settings.xml", "dev.bip.deps.backend") {
                root != null && (Files.isRegularFile(YonDevToolsPaths.projectMavenSettingsPath(root)) ||
                    Files.isRegularFile(root.resolve("settings.xml")))
            }
            check("Node.js / npm", "dev.bip.config") {
                val bin = bip.state.nodeBinDirectoryPath
                Files.isRegularFile(BipFrontendDepsService.resolveNodeExecutable(bin)) &&
                    Files.isRegularFile(BipFrontendDepsService.resolveNpmExecutable(bin))
            }
            check("YMS 核心配置", "dev.bip.yms.syncconfig") {
                YmsConfigSyncService.findInvalidCoreCachedConfigs(bip.effectiveYmsHome(project).resolve("config")).isEmpty()
            }
            if (connections) {
                check("工作台 HTTP 可达性", "dev.bip.config") {
                    val uri = URI(bip.effectiveWorkbenchOrigin())
                    require(uri.scheme in listOf("http", "https") && uri.userInfo == null)
                    val http = uri.toURL().openConnection() as HttpURLConnection
                    try {
                        http.requestMethod = "HEAD"
                        http.instanceFollowRedirects = false
                        http.connectTimeout = 4000
                        http.readTimeout = 4000
                        http.responseCode in 200..499
                    } finally { http.disconnect() }
                }
                check("项目 Maven 仓库配置", "dev.bip.deps.backend") {
                    val file = com.tanner.bip.deps.BipMavenSettingsService.resolveProjectSettingsXmlPath(project)
                    Files.isRegularFile(file) && Files.readString(file).contains(bip.effectiveMavenRepoDomain().removePrefix("https://").removePrefix("http://"))
                }
            }
        }
    }
}

class SyncProjectLibrariesAction : DumbAwareAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val env = UapProjectEnvironment.getInstance(project) ?: return
        if (env.uapHomePath.isBlank()) {
            UapNotifications.notifyMissingNcHome(project)
            return
        }
        try {
            com.tanner.library.action.LibrariesUtil.setLibrariesWithProgress(project, env.uapHomePath, env.activeWebApp)
            UapNotifications.info(project, "类路径已同步", env.uapHomePath)
        } catch (error: com.tanner.base.BusinessException) {
            UapNotifications.error(project, "同步失败", error.message.orEmpty())
        } finally {
            project.getUserData(EnvironmentWidget.KEY)?.refresh()
        }
    }
}

class EnvironmentCheckAction : DumbAwareAction() {
    override fun actionPerformed(e: AnActionEvent) {
        e.project?.let { EnvironmentCheckDialog(it).show() }
    }
}

class EnvironmentCheckDialog(private val owner: Project) : DialogWrapper(owner) {
    private val rows = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
    private val local = JButton("重新检查")
    private val full = JButton("检测连接与依赖")
    private var revision = 0

    init {
        title = "Yon DevTools · 环境健康检查"
        local.addActionListener { check(false) }
        full.addActionListener { check(true) }
        init()
        check(false)
    }

    private fun check(connections: Boolean) {
        val current = ++revision
        rows.removeAll()
        rows.add(JBLabel("正在检查…"))
        rows.revalidate()
        rows.repaint()
        owner.getUserData(EnvironmentWidget.KEY)?.refresh()
        UapBackgroundTasks.runModalSafe(owner, isDisposedCheck = { isDisposed || current != revision },
            onUiPrepare = { full.isEnabled = false; local.isEnabled = false },
            onUiRestore = { full.isEnabled = true; local.isEnabled = true },
            backgroundWork = { EnvironmentCheck.inspect(owner, connections) },
            onFailure = { rows.removeAll(); rows.add(JBLabel("检查失败，请核对当前配置后重试")); rows.revalidate(); rows.repaint() },
            onSuccess = { results ->
                rows.removeAll()
                for (row in results) {
                    val line = JPanel(BorderLayout()).apply { border = JBUI.Borders.empty(4, 8) }
                    line.add(JBLabel((if (row.ok) "✓  " else "⚠  ") + row.title), BorderLayout.CENTER)
                    val action = row.action?.let { ActionManager.getInstance().getAction(it) }
                    if (action != null) {
                        val button = JButton(action.templatePresentation.text ?: "打开配置")
                        button.addActionListener {
                            close(OK_EXIT_CODE)
                            ApplicationManager.getApplication().invokeLater {
                                if (!owner.isDisposed) ActionManager.getInstance().tryToExecute(
                                    action, null, com.intellij.openapi.wm.WindowManager.getInstance().getFrame(owner),
                                    ActionPlaces.UNKNOWN, true
                                )
                            }
                        }
                        line.add(button, BorderLayout.EAST)
                    }
                    line.maximumSize = java.awt.Dimension(Int.MAX_VALUE, JBUI.scale(40))
                    rows.add(line)
                }
                rows.revalidate()
                rows.repaint()
            })
    }

    override fun createCenterPanel() = JPanel(BorderLayout()).apply {
        preferredSize = JBUI.size(540, 420)
        add(JBScrollPane(rows), BorderLayout.CENTER)
        add(JPanel().apply { add(local); add(full) }, BorderLayout.NORTH)
        add(JBLabel("连接检测会访问已配置的工作台及 design 数据源（缺省为首个），不写入数据。"), BorderLayout.SOUTH)
    }

    override fun createActions() = arrayOf(cancelAction)
}
