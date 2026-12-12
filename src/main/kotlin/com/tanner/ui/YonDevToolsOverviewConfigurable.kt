package com.tanner.ui

import com.intellij.ide.DataManager
import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.options.ex.Settings
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.ui.components.JBLabel
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.tanner.base.UapProjectEnvironment
import com.tanner.base.YonDevToolsPaths
import com.tanner.base.YonProjectStackDetector
import com.tanner.bip.config.BipDevConfigurable
import com.tanner.bip.config.BipProjectSettings
import com.tanner.bip.yms.ChromeCdpLauncher
import com.tanner.devconfig.UapDevConfigurable
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JComponent
import kotlin.io.path.exists
import kotlin.io.path.isDirectory

/**
 * Symmetric top-level Settings overview (`Settings -> Tools -> Yon DevTools`),
 * hosting equal peer child pages for `UAP / NCC` and `YonBIP 旗舰版` plus workspace directory management.
 */
class YonDevToolsOverviewConfigurable(private val project: Project) : SearchableConfigurable {

    companion object {
        const val CONFIGURABLE_ID: String = "com.tanner.yon.overview.configurable"
        const val DISPLAY_NAME: String = "Yon DevTools"
    }

    private var rootComponent: JComponent? = null

    override fun getId(): String = CONFIGURABLE_ID

    override fun getDisplayName(): String = DISPLAY_NAME

    override fun createComponent(): JComponent {
        YonProjectStackDetector.invalidateCache(project)
        val stack = YonProjectStackDetector.detectStack(project)
        val uapEnv = UapProjectEnvironment.getInstance(project)
        val bipSettings = BipProjectSettings.getInstance(project)

        val ncHomeText = uapEnv?.uapHomePath?.takeIf { it.isNotBlank() }?.let { path ->
            val ver = uapEnv.uapVersion.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            "已配置 NC Home：$path$ver"
        } ?: "尚未配置 NC Home"

        val bipOrigin = bipSettings.effectiveWorkbenchOrigin()
        val bipText = if (bipOrigin.isNotBlank()) {
            "已配置工作台：$bipOrigin（环境: ${bipSettings.state.envCode.ifBlank { "dev" }}）"
        } else {
            "尚未配置旗舰版联调工作台"
        }

        val projectRoot = YonDevToolsPaths.projectRoot(project)
        val ideaStateFile = projectRoot?.resolve(".idea")?.resolve(YonDevToolsPaths.PROJECT_STATE_STORAGE_FILE)
        val projectWorkDir = projectRoot?.let { YonDevToolsPaths.projectWorkDir(it) }
        val chromeProfileDir = YonDevToolsPaths.chromeProfileDir(project)

        val chromeStatusLabel = JBLabel(formatPathStatus(chromeProfileDir)).apply {
            foreground = UIUtil.getContextHelpForeground()
            font = JBUI.Fonts.smallFont()
        }

        val panel = panel {
            group("当前项目技术栈识别") {
                row("项目名称：") {
                    label(project.name).bold()
                    button("环境健康检查…") { EnvironmentCheckDialog(project).show() }
                    comment("自动识别类型：${stack.displayLabel}")
                }
            }

            group("双栈环境配置导航") {
                row("UAP / NCC：") {
                    button("打开 UAP / NCC 配置…") {
                        navigateToChildConfigurable(UapDevConfigurable.CONFIGURABLE_ID, UapDevConfigurable::class.java)
                    }
                    comment("传统 UAP、NC65、NC6x、NCC 开发（$ncHomeText）")
                }
                row("YonBIP 旗舰版：") {
                    button("打开 YonBIP 旗舰版配置…") {
                        navigateToChildConfigurable(BipDevConfigurable.CONFIGURABLE_ID, BipDevConfigurable::class.java)
                    }
                    comment("旗舰版微服务、私服依赖、本地 YMS 与 Chrome 联调（$bipText）")
                }
            }

            group("工作区与本地缓存目录") {
                if (ideaStateFile != null) {
                    row("项目设置文件：") {
                        textField().applyToComponent {
                            text = ideaStateFile.toString()
                            isEditable = false
                        }.align(AlignX.FILL).resizableColumn()
                        button("打开目录") {
                            openDirectoryOrParent(ideaStateFile)
                        }
                    }
                    row {
                        comment(formatPathStatus(ideaStateFile) + " — 统一存储 YonUapSettings 与 YonBipSettings（敏感凭据存于 IDE PasswordSafe）")
                    }
                }

                if (projectWorkDir != null) {
                    row("项目工作目录：") {
                        textField().applyToComponent {
                            text = projectWorkDir.toString()
                            isEditable = false
                        }.align(AlignX.FILL).resizableColumn()
                        button("打开目录") {
                            openDirectoryOrParent(projectWorkDir)
                        }
                    }
                    row {
                        comment(formatPathStatus(projectWorkDir) + " — 集中存放受管 Maven settings.xml、YPR 工具链与本地覆盖配置（自动生成 .gitignore）")
                    }
                }

                row("联调浏览器缓存：") {
                    textField().applyToComponent {
                        text = chromeProfileDir.toString()
                        isEditable = false
                    }.align(AlignX.FILL).resizableColumn()
                    button("打开目录") {
                        openDirectoryOrParent(chromeProfileDir)
                    }
                    var cleanChromeBtn: JButton? = null
                    cleanChromeBtn = button("清理缓存") {
                        cleanChromeCache(chromeProfileDir, chromeStatusLabel, cleanChromeBtn)
                    }.component
                }
                row {
                    cell(chromeStatusLabel)
                }
            }
        }
        rootComponent = panel
        return panel
    }

    private fun navigateToChildConfigurable(
        configurableId: String,
        fallbackClass: Class<out Configurable>
    ) {
        val anchor = rootComponent
        if (anchor != null) {
            val settings = Settings.KEY.getData(DataManager.getInstance().getDataContext(anchor))
            val target = settings?.find(configurableId) ?: settings?.find(fallbackClass)
            if (settings != null && target != null) {
                settings.select(target)
                return
            }
        }
        ShowSettingsUtil.getInstance().showSettingsDialog(project, fallbackClass)
    }

    private fun formatPathStatus(path: Path): String {
        return if (path.exists()) "状态：已生成" else "状态：尚未生成（按需惰性创建）"
    }

    private fun openDirectoryOrParent(path: Path) {
        val target = when {
            path.isDirectory() -> path
            path.exists() -> path.parent
            path.parent?.isDirectory() == true -> path.parent
            else -> null
        }
        if (target != null && target.exists()) {
            RevealFileAction.openDirectory(target.toFile())
        } else {
            UapNotifications.info(project, "目录尚未创建", "$path 将在首次使用对应功能时自动按需生成")
        }
    }

    private fun cleanChromeCache(chromeDir: Path, statusLabel: JBLabel, triggerButton: JButton? = null) {
        if (!chromeDir.exists()) {
            UapNotifications.info(project, "无需清理", "当前项目尚未生成独立联调 Chrome 缓存目录")
            return
        }
        val confirmed = MessageDialogBuilder.yesNo(
            "清理联调 Chrome 缓存",
            "确定要清理当前项目的独立联调浏览器缓存与自动缓存的会话数据吗？（请先关闭联调 Chrome 窗口）\n$chromeDir"
        ).yesText("清理").noText("取消").asWarning().ask(rootComponent)
        if (!confirmed) return

        UapBackgroundTasks.runModalSafe(
            project = project,
            isDisposedCheck = { rootComponent == null },
            onUiPrepare = { triggerButton?.isEnabled = false },
            onUiRestore = { triggerButton?.isEnabled = true },
            backgroundWork = {
                ChromeCdpLauncher.cleanProjectChromeProfile(project)
                !Files.exists(chromeDir)
            },
            onSuccess = { removed ->
                statusLabel.text = formatPathStatus(chromeDir)
                if (removed) {
                    UapNotifications.info(project, "联调缓存已清理", chromeDir.toString())
                } else {
                    UapNotifications.warn(project, "部分文件正在使用中", "请先关闭联调 Chrome 浏览器窗口后再重试")
                }
            },
            onFailure = { err ->
                statusLabel.text = formatPathStatus(chromeDir)
                UapNotifications.warn(
                    project,
                    "无法清理联调缓存",
                    err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                )
            }
        )
    }

    override fun isModified(): Boolean = false

    override fun apply() {
        // Overview page holds navigation and instant actions only
    }

    override fun disposeUIResources() {
        rootComponent = null
    }
}
