package com.tanner.bip.ypr.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.tanner.bip.config.BipCredentialStore
import com.tanner.bip.config.BipProjectSettings
import com.tanner.bip.deps.BipFrontendProjectScanner
import com.tanner.bip.deps.BipMavenSettingsService
import com.tanner.bip.deps.BipProcessConsoleRunner
import com.tanner.bip.yms.YmsWorkspaceScanner
import com.tanner.bip.ypr.YprArtifactCollector
import com.tanner.bip.ypr.YprCtlMavenResolver
import com.tanner.bip.ypr.YprProductYamlModel
import com.tanner.ui.BulkTableModel
import com.tanner.ui.CheckableTablePanel
import com.tanner.ui.TableUiSupport
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications
import com.tanner.ui.UapUiComponents
import java.awt.Dimension
import java.awt.event.ActionEvent
import java.nio.file.Path
import java.nio.file.Paths
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComponent
import kotlin.io.path.isDirectory

class YprDiscCenterDialog(private val project: Project) : DialogWrapper(project, true) {

    private data class PackagableUnit(
        val code: String,
        val kindLabel: String,
        val relativeDir: String,
        val backendModule: YmsWorkspaceScanner.YmsMicroserviceProject? = null,
        val frontendProject: BipFrontendProjectScanner.FeProjectInfo? = null
    )

    private val workspaceRoot: Path = Paths.get(project.basePath ?: ".")
    private val discCombo = ComboBox<String>()
    private val newDiscBtn = JButton("新建盘目录…")
    private val openYamlBtn = JButton("在编辑器打开 product.yaml")
    private val openOutputBtn = JButton("打开 output 目录")

    // Tab 1: product.yaml core metadata
    private val productCodeField = JBTextField()
    private val productNameField = JBTextField()
    private val showVersionField = JBTextField("c.V3.R6_2407")
    private val descriptionField = JBTextField()
    private val productLineCodeField = JBTextField()
    private val domainCloudField = JBTextField()
    private val domainField = JBTextField()
    private val ymsConsoleUrlField = JBTextField()
    private val ymsConsoleEnvField = JBTextField("dev")
    private val ymsTenantIdField = JBTextField()

    // Tab 2: BE & FE modules checkable table
    private val moduleTableModel = BulkTableModel(
        arrayOf("序号", "打包", "制品编码", "类型", "工程相对路径"),
        arrayOf(
            String::class.java,
            Boolean::class.javaObjectType,
            String::class.java,
            String::class.java,
            String::class.java
        ),
        setOf(1)
    )
    private val moduleCheckTable = CheckableTablePanel(
        model = moduleTableModel,
        checkColumnIndex = 1,
        emptyText = "未在工作区扫描到后端微服务或前端子工程",
        columnWidths = intArrayOf(50, 56, 220, 120, 240),
        trailingActions = listOf(
            TableUiSupport.simpleAction("重新扫描工程", "重新扫描工作区前后端模块", AllIcons.Actions.Refresh) {
                scanWorkspaceUnits()
            }
        )
    )
    private val rebuildArtifactsCheck = JBCheckBox("执行制盘/补丁前重新编译并归集所选前后端制品到 package/", true)

    // Tab 3: Build mode & patch args
    private val buildModeCombo = ComboBox(YprCtlMavenResolver.YprBuildMode.entries.toTypedArray()).apply {
        renderer = SimpleListCellRenderer.create { label, mode, _ ->
            label.text = mode?.displayLabel.orEmpty()
        }
    }
    private val baselineSerialField = JBTextField().apply {
        emptyText.text = "QP 补丁必填：基线产品序列号 (baseline-product-serialNum)"
    }
    private val baselineVersionField = JBTextField().apply {
        emptyText.text = "基线仓补丁 (app-patch) 必填：基线版本号"
    }
    private val yprRepoDirField = UapUiComponents.createDirectoryBrowseField(
        project = project,
        chooserTitle = "选择本地 YPR 基线仓目录 (ypr-path)",
        emptyText = "仅在 app-patch 模式下需要指定"
    )
    private val patchUsageCombo = ComboBox(arrayOf("EMERGENCY", "NORMAL"))

    private var units: List<PackagableUnit> = emptyList()
    private var loadedConfig: YprProductYamlModel.YprProductConfig = YprProductYamlModel.YprProductConfig()

    init {
        title = "YonBIP 旗舰版 — YPR 安装盘与补丁构建中心"
        setOKButtonText("保存配置并开始构建")
        initDiscSelector()
        wireUiListeners()
        init()
        scanWorkspaceUnits()
    }

    private fun initDiscSelector() {
        val existing = YprProductYamlModel.listDiscNames(workspaceRoot).toMutableList()
        if (existing.isEmpty()) {
            val defaultName = project.name.replace(Regex("[^a-zA-Z0-9._-]"), "-").ifBlank { "default-disc" }
            YprProductYamlModel.ensureDiscLayout(workspaceRoot, defaultName) { createDefaultProductConfig(defaultName) }
            existing.add(defaultName)
        }
        discCombo.model = DefaultComboBoxModel(existing.toTypedArray())
        discCombo.selectedIndex = 0
        loadSelectedDiscIntoForm()
    }

    private fun wireUiListeners() {
        discCombo.addActionListener { loadSelectedDiscIntoForm() }
        newDiscBtn.addActionListener { promptCreateNewDisc() }
        openYamlBtn.addActionListener {
            val discDir = currentDiscDirectory() ?: return@addActionListener
            val yamlFile = saveFormToDiscYaml(discDir)
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(yamlFile)
            if (vf != null) {
                close(CANCEL_EXIT_CODE)
                FileEditorManager.getInstance(project).openFile(vf, true)
            }
        }
        openOutputBtn.addActionListener {
            val outDir = currentDiscDirectory()?.resolve("output") ?: return@addActionListener
            if (outDir.isDirectory()) {
                RevealFileAction.openDirectory(outDir.toFile())
            } else {
                UapNotifications.warn(project, "output 目录尚未生成", outDir.toString())
            }
        }
        buildModeCombo.addActionListener { updateModeFieldsState() }
        updateModeFieldsState()
    }

    override fun createCenterPanel(): JComponent {
        val tabs = JBTabbedPane().apply {
            addTab("前后端制品与构建执行", buildExecutionAndModulesTab())
            addTab("产品盘配置 (product.yaml)", buildProductYamlTab())
            preferredSize = Dimension(JBUI.scale(740), JBUI.scale(440))
        }
        return panel {
            row("当前盘目录 (disks/)：") {
                cell(discCombo).align(AlignX.FILL).resizableColumn()
                cell(newDiscBtn)
                cell(openYamlBtn)
                cell(openOutputBtn)
            }
            row {
                cell(tabs).align(Align.FILL).resizableColumn()
            }.resizableRow()
        }
    }

    private fun buildExecutionAndModulesTab(): JComponent {
        val tableCard = moduleCheckTable.createTitledCard("选择要纳入本次制盘或补丁的前后端制品").apply {
            preferredSize = Dimension(JBUI.scale(700), JBUI.scale(210))
        }
        return panel {
            row {
                cell(tableCard).align(Align.FILL).resizableColumn()
            }.resizableRow()
            row {
                cell(rebuildArtifactsCheck)
            }
            group("制盘与补丁构建模式 (iuap-ypr-ctl-v2)") {
                row("构建类型：") {
                    cell(buildModeCombo).align(AlignX.FILL)
                    label("补丁级别：")
                    cell(patchUsageCombo)
                }
                row("基线产品序列号：") {
                    cell(baselineSerialField).align(AlignX.FILL)
                }
                row("基线版本 / YPR 仓：") {
                    cell(baselineVersionField).resizableColumn().align(AlignX.FILL)
                    cell(yprRepoDirField).resizableColumn().align(AlignX.FILL)
                }
            }
        }
    }

    private fun buildProductYamlTab(): JComponent = panel {
        group("产品盘基础标识") {
            row("产品编码 (code)：") {
                cell(productCodeField).align(AlignX.FILL).resizableColumn()
                label("展示版本：")
                cell(showVersionField)
            }
            row("产品名称 (name)：") {
                cell(productNameField).align(AlignX.FILL)
            }
            row("产品描述：") {
                cell(descriptionField).align(AlignX.FILL)
            }
            row("产品线 / 领域云 / 领域：") {
                cell(productLineCodeField).align(AlignX.FILL).resizableColumn()
                cell(domainCloudField).align(AlignX.FILL).resizableColumn()
                cell(domainField).align(AlignX.FILL).resizableColumn()
            }
        }
        group("YMS 控制台出盘参数 (ymsConfig)") {
            row("YMS 控制台地址：") {
                cell(ymsConsoleUrlField).align(AlignX.FILL)
            }
            row("环境编码 / 租户 ID：") {
                cell(ymsConsoleEnvField)
                label("V7 租户 ID (TenantId)：")
                cell(ymsTenantIdField).align(AlignX.FILL).resizableColumn()
            }
        }
    }

    override fun createActions(): Array<Action> {
        val saveOnlyAction = object : AbstractAction("仅保存 product.yaml") {
            override fun actionPerformed(e: ActionEvent?) {
                val discDir = currentDiscDirectory() ?: return
                val saved = saveFormToDiscYaml(discDir)
                LocalFileSystem.getInstance().refreshAndFindFileByNioFile(saved)
                UapNotifications.info(project, "已保存 product.yaml", saved.toString())
            }
        }
        return arrayOf(okAction, saveOnlyAction, cancelAction)
    }

    public override fun doValidate(): ValidationInfo? {
        if (productCodeField.text.isNullOrBlank()) {
            return ValidationInfo("请填写产品盘编码 (product.yaml -> code)", productCodeField)
        }
        if (productNameField.text.isNullOrBlank()) {
            return ValidationInfo("请填写产品盘名称 (product.yaml -> name)", productNameField)
        }
        val mode = buildModeCombo.selectedItem as? YprCtlMavenResolver.YprBuildMode
            ?: YprCtlMavenResolver.YprBuildMode.PRODUCT_DISC
        val selectedCodes = collectSelectedCodes()
        if (mode != YprCtlMavenResolver.YprBuildMode.PRODUCT_DISC && selectedCodes.isEmpty()) {
            return ValidationInfo("构建补丁包时请至少勾选一个前后端模块")
        }
        if (mode == YprCtlMavenResolver.YprBuildMode.QP_PATCH && baselineSerialField.text.isNullOrBlank()) {
            return ValidationInfo("构建紧急 / QP 补丁包必须填写基线产品序列号", baselineSerialField)
        }
        if (mode == YprCtlMavenResolver.YprBuildMode.APP_PATCH) {
            if (baselineVersionField.text.isNullOrBlank()) {
                return ValidationInfo("构建基线仓对比补丁必须填写基线版本号", baselineVersionField)
            }
            if (yprRepoDirField.text.isBlank()) {
                return ValidationInfo("构建基线仓对比补丁必须选择本地 YPR 基线仓目录", yprRepoDirField)
            }
        }
        return null
    }

    override fun doOKAction() {
        val discDir = currentDiscDirectory() ?: return
        val selectedUnits = collectSelectedUnits()
        val selectedCodes = selectedUnits.map { it.code }
        val mode = buildModeCombo.selectedItem as? YprCtlMavenResolver.YprBuildMode
            ?: YprCtlMavenResolver.YprBuildMode.PRODUCT_DISC
        val shouldRebuild = rebuildArtifactsCheck.isSelected
        val serialNum = baselineSerialField.text.trim()
        val baselineVer = baselineVersionField.text.trim()
        val yprRepo = yprRepoDirField.text.trim().takeIf { it.isNotEmpty() }?.let { Paths.get(it) }
        val usage = (patchUsageCombo.selectedItem as? String).orEmpty().ifBlank { "EMERGENCY" }

        val yamlPath = saveFormToDiscYaml(discDir)
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(yamlPath)
        val prodCode = productCodeField.text.trim()
        val prodName = productNameField.text.trim()

        super.doOKAction()

        UapBackgroundTasks.run(
            project = project,
            title = "正在准备旗舰版 YPR 制品归集与制盘引擎…",
            backgroundWork = { indicator ->
                val settingsXml = BipMavenSettingsService.ensureAndBindProjectMavenSettings(project, overwriteExisting = false)
                if (shouldRebuild && selectedUnits.isNotEmpty()) {
                    val beList = selectedUnits.mapNotNull { it.backendModule }
                    val feList = selectedUnits.mapNotNull { it.frontendProject }
                    YprArtifactCollector.stageSelectedArtifacts(
                        project = project,
                        discDirectory = discDir,
                        backendModules = beList,
                        frontendProjects = feList,
                        workspaceRoot = workspaceRoot,
                        indicator = indicator
                    )
                } else {
                    YprArtifactCollector.purgeDsStoreFiles(discDir.resolve("package"))
                    YprArtifactCollector.purgeDsStoreFiles(discDir.resolve("scripts"))
                }

                val yprCtlJar = YprCtlMavenResolver.resolveYprCtlJar(project, indicator)
                val req = YprCtlMavenResolver.YprCtlRequest(
                    mode = mode,
                    discDirectory = discDir,
                    settingsXmlPath = settingsXml,
                    modules = selectedCodes,
                    baselineProductSerialNum = serialNum,
                    baselineVersion = baselineVer,
                    localYprRepoPath = yprRepo,
                    productCode = prodCode,
                    productName = prodName,
                    patchUsage = usage
                )
                YprCtlMavenResolver.buildJavaExecutionCommandLine(project, yprCtlJar, req)
            },
            onSuccess = { javaCmd ->
                val discName = discDir.fileName.toString()
                BipProcessConsoleRunner.runInRunToolWindow(
                    project = project,
                    tabTitle = "YonBIP YPR:${mode.name} ($discName)",
                    commandLine = javaCmd
                ) { exitCode ->
                    val outDir = discDir.resolve("output")
                    LocalFileSystem.getInstance().refreshAndFindFileByNioFile(outDir)?.refresh(true, true)
                    if (exitCode == 0) {
                        UapNotifications.info(
                            project,
                            "旗舰版 YPR 构建成功 ($discName)",
                            "产物已输出至 $outDir"
                        )
                    } else {
                        UapNotifications.error(
                            project,
                            "旗舰版 YPR 构建失败 (exit=$exitCode)",
                            "请查看底部 Run 工具窗口的制盘控制台日志排查详细原因"
                        )
                    }
                }
            },
            errorNotificationTitle = "YPR 制品归集或构建准备失败"
        )
    }

    private fun promptCreateNewDisc() {
        val rawName = Messages.showInputDialog(
            project,
            "请输入新产品盘目录名称（将创建在 disks/<名称>/ 下）：",
            "新建旗舰版产品盘目录",
            Messages.getQuestionIcon()
        )?.trim().orEmpty()
        if (rawName.isEmpty()) return
        val safeName = rawName.replace(Regex("[^a-zA-Z0-9._-]"), "-")
        YprProductYamlModel.ensureDiscLayout(workspaceRoot, safeName) { createDefaultProductConfig(safeName) }

        val all = YprProductYamlModel.listDiscNames(workspaceRoot)
        discCombo.model = DefaultComboBoxModel(all.toTypedArray())
        discCombo.selectedItem = safeName
        loadSelectedDiscIntoForm()
    }

    private fun currentDiscDirectory(): Path? {
        val name = (discCombo.selectedItem as? String)?.trim().orEmpty()
        if (name.isEmpty()) return null
        return YprProductYamlModel.ensureDiscLayout(workspaceRoot, name) { createDefaultProductConfig(name) }
    }

    private fun createDefaultProductConfig(discName: String): YprProductYamlModel.YprProductConfig {
        val bipSettings = BipProjectSettings.getInstance(project)
        val state = bipSettings.state
        return YprProductYamlModel.YprProductConfig(
            code = discName,
            name = discName,
            ymsConfig = YprProductYamlModel.YprYmsConfig(
                ymsConsoleUrl = bipSettings.effectiveYmsCloudOrigin().ifBlank { bipSettings.effectiveWorkbenchOrigin() },
                ymsConsoleEnv = state.envCode.ifBlank { "dev" },
                ymsConsoleAccessKey = state.accessKey,
                ymsConsoleAccessSecret = BipCredentialStore.getAccessSecret(project)
            )
        )
    }

    private fun loadSelectedDiscIntoForm() {
        val discDir = currentDiscDirectory() ?: return
        val cfg = YprProductYamlModel.loadDiscConfig(discDir)
        loadedConfig = cfg

        val bipSettings = BipProjectSettings.getInstance(project)
        productCodeField.text = cfg.code.ifBlank { discDir.fileName.toString() }
        productNameField.text = cfg.name.ifBlank { productCodeField.text }
        showVersionField.text = cfg.showVersion.ifBlank { "c.V3.R6_2407" }
        descriptionField.text = cfg.description
        productLineCodeField.text = cfg.productLineCode
        domainCloudField.text = cfg.domainCloud
        domainField.text = cfg.domain
        ymsConsoleUrlField.text = cfg.ymsConfig.ymsConsoleUrl.ifBlank {
            bipSettings.effectiveYmsCloudOrigin().ifBlank { bipSettings.effectiveWorkbenchOrigin() }
        }
        ymsConsoleEnvField.text = cfg.ymsConfig.ymsConsoleEnv.ifBlank { bipSettings.state.envCode.ifBlank { "dev" } }
        ymsTenantIdField.text = cfg.ymsConfig.ymsConsoleTenantId

        refreshTableChecksFromConfig()
    }

    private fun saveFormToDiscYaml(discDir: Path): Path {
        val bipSettings = BipProjectSettings.getInstance(project)
        loadedConfig.code = productCodeField.text.trim()
        loadedConfig.name = productNameField.text.trim()
        loadedConfig.showVersion = showVersionField.text.trim().ifBlank { "c.V3.R6_2407" }
        loadedConfig.description = descriptionField.text.trim()
        loadedConfig.productLineCode = productLineCodeField.text.trim()
        loadedConfig.domainCloud = domainCloudField.text.trim()
        loadedConfig.domain = domainField.text.trim()
        loadedConfig.ymsConfig.ymsConsoleUrl = ymsConsoleUrlField.text.trim()
        loadedConfig.ymsConfig.ymsConsoleEnv = ymsConsoleEnvField.text.trim().ifBlank { "dev" }
        loadedConfig.ymsConfig.ymsConsoleTenantId = ymsTenantIdField.text.trim()
        if (loadedConfig.ymsConfig.ymsConsoleAccessKey.isBlank()) {
            loadedConfig.ymsConfig.ymsConsoleAccessKey = bipSettings.state.accessKey.trim()
        }
        if (loadedConfig.ymsConfig.ymsConsoleAccessSecret.isBlank()) {
            loadedConfig.ymsConfig.ymsConsoleAccessSecret = BipCredentialStore.getAccessSecret(project).trim()
        }

        val selectedCodes = collectSelectedCodes()
        if (selectedCodes.isNotEmpty()) {
            YprProductYamlModel.mergeSelectedModulesIntoDependencies(loadedConfig, selectedCodes)
        }
        return YprProductYamlModel.saveDiscConfig(discDir, loadedConfig)
    }

    private fun scanWorkspaceUnits() {
        moduleCheckTable.setBusy(true)
        UapBackgroundTasks.run(
            project = project,
            title = "正在扫描工作区可出盘的前后端制品模块…",
            onUiRestore = { moduleCheckTable.setBusy(false) },
            backgroundWork = {
                val beScan = YmsWorkspaceScanner.scan(workspaceRoot)
                val feList = BipFrontendProjectScanner.scanWorkspace(workspaceRoot)
                val result = mutableListOf<PackagableUnit>()
                for (be in beScan.microservices) {
                    val rel = runCatching { workspaceRoot.relativize(be.moduleDir).toString() }
                        .getOrDefault(be.moduleDir.fileName.toString())
                    result.add(
                        PackagableUnit(
                            code = be.moduleName,
                            kindLabel = "后端微服务 (WAR)",
                            relativeDir = rel.ifEmpty { "." },
                            backendModule = be
                        )
                    )
                }
                for (fe in feList) {
                    val code = fe.domainKey.ifBlank { fe.name }
                    val rel = runCatching { workspaceRoot.relativize(fe.directory).toString() }
                        .getOrDefault(fe.directory.fileName.toString())
                    result.add(
                        PackagableUnit(
                            code = code,
                            kindLabel = "前端 [${fe.framework.name}] (ZIP)",
                            relativeDir = rel.ifEmpty { "." },
                            frontendProject = fe
                        )
                    )
                }
                result
            },
            onSuccess = { list ->
                units = list
                refreshTableChecksFromConfig()
            }
        )
    }

    private fun refreshTableChecksFromConfig() {
        val declaredCodes = loadedConfig.dependencies.filter { it.installFlag }.map { it.code }.toSet()
        val defaultCheckAll = declaredCodes.isEmpty()
        val rows = units.mapIndexed { index, unit ->
            val checked = if (defaultCheckAll) true else unit.code in declaredCodes
            arrayOf<Any?>(
                (index + 1).toString(),
                checked,
                unit.code,
                unit.kindLabel,
                unit.relativeDir
            )
        }
        moduleCheckTable.replaceRows(rows)
    }

    private fun collectSelectedUnits(): List<PackagableUnit> {
        val selected = mutableListOf<PackagableUnit>()
        for (row in 0 until moduleTableModel.rowCount) {
            if (moduleTableModel.getValueAt(row, 1) == true && row in units.indices) {
                selected.add(units[row])
            }
        }
        return selected
    }

    private fun collectSelectedCodes(): List<String> = collectSelectedUnits().map { it.code }

    private fun updateModeFieldsState() {
        val mode = buildModeCombo.selectedItem as? YprCtlMavenResolver.YprBuildMode
            ?: YprCtlMavenResolver.YprBuildMode.PRODUCT_DISC
        patchUsageCombo.isEnabled = mode != YprCtlMavenResolver.YprBuildMode.PRODUCT_DISC
        baselineSerialField.isEnabled = mode != YprCtlMavenResolver.YprBuildMode.PRODUCT_DISC
        baselineVersionField.isEnabled = mode == YprCtlMavenResolver.YprBuildMode.APP_PATCH
        yprRepoDirField.isEnabled = mode == YprCtlMavenResolver.YprBuildMode.APP_PATCH
    }
}
