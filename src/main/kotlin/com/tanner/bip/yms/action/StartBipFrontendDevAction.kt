package com.tanner.bip.yms.action

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.tanner.bip.deps.BipFrontendDepsService
import com.tanner.bip.deps.BipFrontendProjectScanner
import com.tanner.bip.deps.BipProcessConsoleRunner
import com.tanner.bip.yms.ChromeCdpLauncher
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications
import java.nio.file.Path
import java.nio.file.Paths
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent

class StartBipFrontendDevAction : AnAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val basePath = project.basePath ?: return
        val workspaceRoot = Paths.get(basePath)

        UapBackgroundTasks.run(
            project = project,
            title = "正在扫描工作区前端工程…",
            backgroundWork = {
                BipFrontendProjectScanner.scanWorkspace(workspaceRoot)
            },
            onSuccess = { feProjects ->
                if (feProjects.isEmpty()) {
                    UapNotifications.warn(project, "未检测到前端工程", "工作区下未扫描到包含 package.json 的前端子目录")
                    return@run
                }
                if (feProjects.size == 1) {
                    val only = feProjects.first()
                    val preferredScript = pickDefaultDevScript(only.scripts, only.framework)
                    if (preferredScript != null) {
                        launchFrontendScript(project, only, preferredScript)
                        return@run
                    }
                }
                FrontendLaunchChooserDialog(project, workspaceRoot, feProjects).show()
            }
        )
    }

    private class FrontendLaunchChooserDialog(
        private val project: Project,
        private val workspaceRoot: Path,
        private val feProjects: List<BipFrontendProjectScanner.FeProjectInfo>
    ) : DialogWrapper(project, true) {

        private val projectCombo = ComboBox(feProjects.toTypedArray()).apply {
            renderer = object : com.intellij.ui.SimpleListCellRenderer<BipFrontendProjectScanner.FeProjectInfo>() {
                override fun customize(
                    list: javax.swing.JList<out BipFrontendProjectScanner.FeProjectInfo>,
                    value: BipFrontendProjectScanner.FeProjectInfo?,
                    index: Int,
                    selected: Boolean,
                    hasFocus: Boolean
                ) {
                    text = value?.displayLabel(workspaceRoot).orEmpty()
                }
            }
        }
        private val scriptCombo = ComboBox<String>()

        init {
            title = "启动旗舰版前端本地开发服务"
            setOKButtonText("启动开发服务")
            projectCombo.addActionListener { refreshScripts() }
            refreshScripts()
            init()
        }

        private fun refreshScripts() {
            val selected = projectCombo.selectedItem as? BipFrontendProjectScanner.FeProjectInfo ?: return
            val ordered = orderScriptsForDev(selected.scripts, selected.framework)
            scriptCombo.model = DefaultComboBoxModel(ordered.toTypedArray())
            val preferred = pickDefaultDevScript(selected.scripts, selected.framework)
            if (preferred != null) {
                scriptCombo.selectedItem = preferred
            }
        }

        override fun createCenterPanel(): JComponent = panel {
            row("前端子工程：") {
                cell(projectCombo).align(AlignX.FILL)
            }
            row("启动脚本 (npm run)：") {
                cell(scriptCombo).align(AlignX.FILL)
                    .comment("将在 IDEA 底部 Run 工具窗口启动隔离的本地前端服务，不污染全局环境")
            }
        }

        override fun doOKAction() {
            val selectedProj = projectCombo.selectedItem as? BipFrontendProjectScanner.FeProjectInfo ?: return
            val scriptName = scriptCombo.selectedItem as? String
            if (scriptName.isNullOrBlank()) {
                UapNotifications.warn(project, "缺少可执行脚本", "${selectedProj.name} 的 package.json 中未定义 scripts")
                return
            }
            super.doOKAction()
            launchFrontendScript(project, selectedProj, scriptName)
        }
    }

    companion object {
        private val DEV_SCRIPT_PRIORITY = listOf("dev", "start", "serve", "debug", "watch")
        private val MDF_DEV_SCRIPT_PRIORITY = listOf("debug", "dev", "start", "serve", "watch")

        @JvmName("pickDefaultDevScript")
        @JvmOverloads
        internal fun pickDefaultDevScript(
            scripts: Set<String>,
            framework: BipFrontendProjectScanner.FeFramework? = null
        ): String? {
            val priority = if (framework == BipFrontendProjectScanner.FeFramework.MDF) {
                MDF_DEV_SCRIPT_PRIORITY
            } else {
                DEV_SCRIPT_PRIORITY
            }
            return priority.firstOrNull { it in scripts }
        }

        @JvmOverloads
        internal fun orderScriptsForDev(
            scripts: Set<String>,
            framework: BipFrontendProjectScanner.FeFramework? = null
        ): List<String> {
            val priority = if (framework == BipFrontendProjectScanner.FeFramework.MDF) {
                MDF_DEV_SCRIPT_PRIORITY
            } else {
                DEV_SCRIPT_PRIORITY
            }
            val clean = scripts.filter { !it.startsWith("_") }
            val prioritized = priority.filter { it in clean }
            val rest = clean.filter { it !in prioritized }.sorted()
            return prioritized + rest
        }

        private fun launchFrontendScript(
            project: Project,
            feProject: BipFrontendProjectScanner.FeProjectInfo,
            scriptName: String
        ) {
            ApplicationManager.getApplication().executeOnPooledThread {
                try {
                    val registryUrl = BipFrontendDepsService.resolveNpmRegistryPlan(project).primaryRegistry
                    val cmd = BipFrontendDepsService.buildNpmScriptCommandLine(
                        feDirectory = feProject.directory,
                        scriptName = scriptName,
                        project = project,
                        registryUrl = registryUrl
                    )
                    BipProcessConsoleRunner.runInRunToolWindow(
                        project = project,
                        tabTitle = "YonBIP FE:${feProject.name} ($scriptName)",
                        commandLine = cmd
                    )
                    ChromeCdpLauncher.syncIfAliveAndEnsureWatchdog(project)
                } catch (e: Exception) {
                    ApplicationManager.getApplication().invokeLater {
                        if (!project.isDisposed) {
                            UapNotifications.error(project, "启动前端开发服务失败", e.message ?: e.javaClass.simpleName)
                        }
                    }
                }
            }
        }
    }
}
