package com.tanner.bip.yms.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.tanner.bip.client.BipNetworkUtil
import com.tanner.bip.config.BipProjectSdkHelper
import com.tanner.bip.config.BipProjectSettings
import com.tanner.bip.yms.RdbgaCodec
import com.tanner.bip.yms.YmsConfigSyncService
import com.tanner.bip.yms.YmsHomeDeployService
import com.tanner.bip.yms.YmsRunConfigGenerator
import com.tanner.bip.yms.YmsWorkspaceScanner
import com.tanner.logwatcher.UapToolWindowContentBuilder
import com.tanner.ui.BulkTableModel
import com.tanner.ui.CheckableTablePanel
import com.tanner.ui.TableUiSupport
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications
import java.awt.Dimension
import java.awt.event.ActionEvent
import java.nio.file.Paths
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JButton
import javax.swing.JComponent

class YmsLaunchDialog(private val project: Project) : DialogWrapper(project, true) {

    enum class LaunchActionMode {
        DEBUG,
        RUN,
        GENERATE_ONLY
    }

    private data class CandidateModule(
        val name: String,
        val context: String,
        val sourceLabel: String
    )

    private val tableModel = BulkTableModel(
        arrayOf("序号", "启用", "微服务模块名", "Context 路径", "来源状态"),
        arrayOf(
            String::class.java,
            Boolean::class.javaObjectType,
            String::class.java,
            String::class.java,
            String::class.java
        ),
        setOf(1)
    )

    private val checkTable = CheckableTablePanel(
        model = tableModel,
        checkColumnIndex = 1,
        emptyText = "未扫描到工作区或 YMS Home 中的微服务模块",
        columnWidths = intArrayOf(50, 56, 220, 160, 140),
        trailingActions = listOf(
            TableUiSupport.simpleAction("刷新扫描", "重新扫描工作区与 YMS Home 模块", AllIcons.Actions.Refresh) {
                reloadModuleCandidates()
            }
        )
    )

    private val forceRedeployCheck = JBCheckBox("重新编译并覆盖已部署的微服务模块", false)
    private val rdbgaPreviewField = JBTextField().apply {
        isEditable = false
        emptyText.text = "勾选要启动的微服务后自动预览 RDBGA 明文路由"
    }
    private val portStatusLabel = JBLabel().apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.smallFont()
    }
    private val localOverrideBtn = JButton("编辑本地覆盖配置 (yms_middleware.json)")

    private var candidates: List<CandidateModule> = emptyList()

    init {
        title = "YonBIP 旗舰版 — 本地 YMS 微服务部署与联调启动"
        setOKButtonText("部署并 Debug 调试")
        init()
        checkTable.addCheckStateListener { _, _ -> updateRdbgaPreview() }
        localOverrideBtn.addActionListener {
            YmsConfigSyncService.createOrOpenLocalMiddlewareOverride(project)
        }
        reloadModuleCandidates()
    }

    override fun createCenterPanel(): JComponent {
        val tableCard = checkTable.createTitledCard("选择要启动联调的 YMS 微服务模块（支持键盘直接检索）").apply {
            preferredSize = Dimension(JBUI.scale(700), JBUI.scale(280))
        }
        return panel {
            row {
                cell(tableCard).align(Align.FILL).resizableColumn()
            }.resizableRow()
            row {
                cell(forceRedeployCheck)
                cell(localOverrideBtn)
            }
            group("联调路由与端口状态预览") {
                row("RDBGA 明文：") {
                    cell(rdbgaPreviewField).align(AlignX.FILL)
                }
                row {
                    cell(portStatusLabel)
                }
            }
        }
    }

    override fun createActions(): Array<Action> {
        val runWithoutDebugAction = object : AbstractAction("部署并普通运行") {
            override fun actionPerformed(e: ActionEvent?) {
                executeWorkflow(LaunchActionMode.RUN)
            }
        }
        val generateOnlyAction = object : AbstractAction("仅生成运行配置") {
            override fun actionPerformed(e: ActionEvent?) {
                executeWorkflow(LaunchActionMode.GENERATE_ONLY)
            }
        }
        return arrayOf(okAction, runWithoutDebugAction, generateOnlyAction, cancelAction)
    }

    override fun doOKAction() {
        executeWorkflow(LaunchActionMode.DEBUG)
    }

    private fun reloadModuleCandidates() {
        val basePath = project.basePath ?: return
        val settings = BipProjectSettings.getInstance(project)
        val ymsHome = settings.effectiveYmsHome(project)
        val savedSelection = settings.state.selectedModules.toSet()

        checkTable.setBusy(true)
        UapBackgroundTasks.runModalSafe(
            project = project,
            isDisposedCheck = { isDisposed },
            onUiRestore = { checkTable.setBusy(false) },
            backgroundWork = {
                val wsScan = YmsWorkspaceScanner.scan(Paths.get(basePath))
                val deployed = YmsHomeDeployService.scanDeployedModules(ymsHome)
                val deployedMap = deployed.associateBy { it.name }
                val merged = LinkedHashMap<String, CandidateModule>()

                for (ms in wsScan.microservices) {
                    val status = if (ms.moduleName in deployedMap) "工作区源码 + 已部署" else "工作区源码（待部署）"
                    merged[ms.moduleName] = CandidateModule(ms.moduleName, ms.contextPath, status)
                }
                for (dep in deployed) {
                    if (dep.name !in merged) {
                        merged[dep.name] = CandidateModule(dep.name, dep.context, "YMS Home 已部署宿主")
                    }
                }
                merged.values.toList()
            },
            onSuccess = { list ->
                candidates = list
                val defaultCheckAll = savedSelection.isEmpty()
                val rows = list.mapIndexed { idx, item ->
                    val checked = if (defaultCheckAll) true else item.name in savedSelection
                    arrayOf<Any?>(
                        (idx + 1).toString(),
                        checked,
                        item.name,
                        item.context,
                        item.sourceLabel
                    )
                }
                checkTable.replaceRows(rows)
                updateRdbgaPreview()
            }
        )
    }

    private fun collectSelectedNames(): Set<String> {
        val names = LinkedHashSet<String>()
        for (row in 0 until tableModel.rowCount) {
            if (tableModel.getValueAt(row, 1) == true) {
                val name = tableModel.getValueAt(row, 2)?.toString().orEmpty()
                if (name.isNotBlank()) names.add(name)
            }
        }
        return names
    }

    private fun updateRdbgaPreview() {
        val settings = BipProjectSettings.getInstance(project).state
        val bindIp = BipNetworkUtil.resolveLocalBindIpv4(settings.serverBindAddress, settings.serverBindAddressPattern)
        val port = settings.serverPort
        val selected = collectSelectedNames()
        val items = candidates.filter { it.name in selected }
            .map { RdbgaCodec.RdbgaItem(it.name, it.context, bindIp, port) }
        rdbgaPreviewField.text = RdbgaCodec.mergeAndFormatPlain(items, settings.externalRdbgaEntries)

        val portFree = BipNetworkUtil.isLocalPortAvailable(port)
        val portDesc = if (portFree) "空闲可用" else "已被占用（若已有 YMS 实例运行中请先停止）"
        portStatusLabel.text = "本机绑定地址：$bindIp:$port ($portDesc)  |  YMS Home：${BipProjectSettings.getInstance(project).effectiveYmsHome(project)}"
    }

    private fun executeWorkflow(mode: LaunchActionMode) {
        val selectedNames = collectSelectedNames()
        if (selectedNames.isEmpty()) {
            Messages.showWarningDialog(project, "请至少勾选一个需要部署或启动的 YMS 微服务模块", "未选择微服务模块")
            return
        }

        if (!BipProjectSdkHelper.ensureCompatibleProjectSdkOnEdt(project)) {
            return
        }

        val bipSettings = BipProjectSettings.getInstance(project)
        if (!bipSettings.isPlatformConfigured(project)) {
            close(CANCEL_EXIT_CODE)
            UapNotifications.notifyMissingBipConfig(project)
            return
        }

        val port = bipSettings.state.serverPort
        if (mode != LaunchActionMode.GENERATE_ONLY && !BipNetworkUtil.isLocalPortAvailable(port)) {
            val proceed = Messages.showYesNoDialog(
                project,
                "检测到本地端口 $port 当前已被占用，直接启动可能会报端口冲突。是否仍继续？",
                "端口已被占用",
                "继续执行",
                "取消",
                Messages.getWarningIcon()
            )
            if (proceed != Messages.YES) {
                return
            }
        }

        bipSettings.state.selectedModules = selectedNames.toMutableList()
        val forceRedeploy = forceRedeployCheck.isSelected
        close(OK_EXIT_CODE)

        UapBackgroundTasks.run(
            project = project,
            title = "正在部署 YMS Home 并同步旗舰版平台配置…",
            backgroundWork = { indicator ->
                val ymsHome = YmsHomeDeployService.deploySelectedModules(
                    project = project,
                    selectedModuleNames = selectedNames,
                    forceRedeployExisting = forceRedeploy,
                    indicator = indicator
                )
                val deployedAll = YmsHomeDeployService.scanDeployedModules(ymsHome)
                val activeModules = deployedAll.filter { it.name in selectedNames }
                    .ifEmpty { deployedAll }

                indicator.text = "正在拉取远端 YMS 配置中心、节点映射与 SSL 证书…"
                val syncSummary = YmsConfigSyncService.syncAllToYmsHome(project, ymsHome, activeModules)
                Triple(ymsHome, activeModules, syncSummary)
            },
            onSuccess = { (ymsHome, activeModules, syncSummary) ->
                try {
                    val runSettings = YmsRunConfigGenerator.createOrUpdateRunConfiguration(
                        project = project,
                        ymsHome = ymsHome,
                        activeModules = activeModules
                    )
                    syncSummary.warnings.forEach { warnMsg ->
                        UapNotifications.warn(project, "YMS 配置同步提示", warnMsg)
                    }
                    when (mode) {
                        LaunchActionMode.DEBUG -> {
                            UapToolWindowContentBuilder.activateYmsLogWatcherTab(project)
                            YmsRunConfigGenerator.executeRunConfiguration(runSettings, debugMode = true)
                            UapNotifications.info(project, "正在以 Debug 模式启动 YMS", "已加载 ${activeModules.size} 个微服务并注入 RDBGA 路由")
                        }
                        LaunchActionMode.RUN -> {
                            UapToolWindowContentBuilder.activateYmsLogWatcherTab(project)
                            YmsRunConfigGenerator.executeRunConfiguration(runSettings, debugMode = false)
                            UapNotifications.info(project, "正在启动 YMS 微服务", "已加载 ${activeModules.size} 个微服务并注入 RDBGA 路由")
                        }
                        LaunchActionMode.GENERATE_ONLY -> {
                            UapNotifications.info(
                                project,
                                "YMS 运行配置已就绪",
                                "已生成并选中「${YmsRunConfigGenerator.DEFAULT_RUN_CONFIG_NAME}」，可随时点击 IDEA 顶部运行/调试按钮启动"
                            )
                        }
                    }
                } catch (e: Exception) {
                    UapNotifications.error(project, "生成 YMS 运行配置失败", e.message ?: e.javaClass.simpleName)
                }
            },
            errorNotificationTitle = "YMS 本地部署或配置同步失败"
        )
    }

    override fun getDimensionServiceKey(): String = "yon.devtools.bip.yms.launch.dialog"
}
