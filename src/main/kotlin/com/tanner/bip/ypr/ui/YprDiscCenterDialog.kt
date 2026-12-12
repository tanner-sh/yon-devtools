package com.tanner.bip.ypr.ui

import com.tanner.ui.UiPrefs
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
import com.tanner.base.BusinessException
import com.tanner.base.YonDevToolsPaths
import com.tanner.bip.config.BipCredentialStore
import com.tanner.bip.config.BipProjectSdkHelper
import com.tanner.bip.config.BipProjectSettings
import com.tanner.bip.deps.BipFrontendProjectScanner
import com.tanner.bip.deps.BipMavenSettingsService
import com.tanner.bip.deps.BipProcessConsoleRunner
import com.tanner.bip.script.EngineScriptDownloader
import com.tanner.bip.yms.YmsWorkspaceScanner
import com.tanner.bip.ypr.BipSqlModuleScanner
import com.tanner.bip.ypr.YprArtifactCollector
import com.tanner.bip.ypr.YprCtlMavenResolver
import com.tanner.bip.ypr.YprDiscArchiveNormalizer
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
import javax.swing.JList
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

private val buildStages = listOf("环境与内核", "配置与暂存", "后端", "前端", "脚本与平台配置", "制盘", "校验与发布")
private fun stageTitle(step: Int) = "$step/${buildStages.size} ${buildStages[step - 1]}"

class YprDiscCenterDialog(private val project: Project) : DialogWrapper(project, true) {

    private data class PackagableUnit(
        val code: String,
        val kindLabel: String,
        val relativeDir: String,
        val backendModule: YmsWorkspaceScanner.YmsMicroserviceProject? = null,
        val frontendProject: BipFrontendProjectScanner.FeProjectInfo? = null,
        val sqlModule: BipSqlModuleScanner.SqlScriptModule? = null
    )

    private val workspaceRoot: Path = Paths.get(project.basePath ?: ".")
    private val prefs = UiPrefs(project, "ypr")
    private val moduleFilter = JBTextField()
    private val discCombo = ComboBox<String>()
    private val newDiscBtn = JButton("新建盘目录…")
    private val openYamlBtn = JButton("编辑 product.yaml")
    private val openStandardXmlBtn = JButton("编辑 standard.xml")
    private val openOutputBtn = JButton("打开 output")

    // Tab 1: Version preset + product.yaml core metadata
    private var suppressPresetSync = false
    private val generationCombo = ComboBox(YprProductYamlModel.YprPlatformGeneration.entries.toTypedArray()).apply {
        renderer = object : SimpleListCellRenderer<YprProductYamlModel.YprPlatformGeneration>() {
            override fun customize(
                list: JList<out YprProductYamlModel.YprPlatformGeneration>,
                value: YprProductYamlModel.YprPlatformGeneration?,
                index: Int,
                selected: Boolean,
                hasFocus: Boolean
            ) {
                text = value?.displayLabel.orEmpty()
            }
        }
    }
    private val linePresetCombo = ComboBox(YprProductYamlModel.YprProductLinePreset.entries.toTypedArray()).apply {
        renderer = object : SimpleListCellRenderer<YprProductYamlModel.YprProductLinePreset>() {
            override fun customize(
                list: JList<out YprProductYamlModel.YprProductLinePreset>,
                value: YprProductYamlModel.YprProductLinePreset?,
                index: Int,
                selected: Boolean,
                hasFocus: Boolean
            ) {
                text = value?.displayLabel.orEmpty()
            }
        }
    }
    private val productCodeField = JBTextField()
    private val productNameField = JBTextField()
    private val showVersionField = JBTextField()
    private val needMultilangCheck = JBCheckBox("生成多语元数据文件 (needMultilang，V6 默认开启)", true)
    private val descriptionField = JBTextField()
    private val productLineCodeField = JBTextField("c")
    private val domainCloudField = JBTextField("udm-domain")
    private val domainField = JBTextField("udm")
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
    private val scriptSourceDirField = UapUiComponents.createDirectoryBrowseField(
        project = project,
        chooserTitle = "选择要归集至安装盘/补丁盘 scripts/ 的脚本源目录",
        emptyText = "选填，留空自动使用盘内 scripts/（若已配置平台脚本目录会自动同步）",
        fallbackPathSupplier = { workspaceRoot.toString() }
    )

    // Build mode & patch args
    private val buildModeCombo = ComboBox(YprCtlMavenResolver.YprBuildMode.entries.toTypedArray()).apply {
        renderer = object : SimpleListCellRenderer<YprCtlMavenResolver.YprBuildMode>() {
            override fun customize(
                list: JList<out YprCtlMavenResolver.YprBuildMode>,
                value: YprCtlMavenResolver.YprBuildMode?,
                index: Int,
                selected: Boolean,
                hasFocus: Boolean
            ) {
                text = value?.displayLabel.orEmpty()
            }
        }
    }
    private val baselineSerialField = JBTextField().apply {
        emptyText.text = "支持直接填序列号或完整基线盘包名（自动适配 V5 下划线 / V6 点号截取）"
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
        title = "YonBIP 旗舰版 — YPR 安装盘与补丁构建中心 (支持 V5 / V6 / R6)"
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
            existing.add(defaultName)
        }
        discCombo.model = DefaultComboBoxModel(existing.toTypedArray())
        discCombo.selectedIndex = existing.indexOf(prefs["disc"]).coerceAtLeast(0)
        buildModeCombo.selectedItem = YprCtlMavenResolver.YprBuildMode.entries.firstOrNull {
            it.name == prefs["mode"]
        } ?: YprCtlMavenResolver.YprBuildMode.PRODUCT_DISC
        initDefaultScriptSourceDir()
        loadSelectedDiscIntoForm()
    }

    private fun initDefaultScriptSourceDir() {
        val saved = BipProjectSettings.getInstance(project).state.yprScriptSourceDir.trim()
        val rawMetadataScriptsDir = YonDevToolsPaths.defaultScriptsDir(workspaceRoot)
        scriptSourceDirField.text = when {
            saved.isNotEmpty() && runCatching { Paths.get(saved).isDirectory() }.getOrDefault(false) -> saved
            rawMetadataScriptsDir.isDirectory() && !BipSqlModuleScanner.isSqlScriptModuleDirectory(rawMetadataScriptsDir) ->
                rawMetadataScriptsDir.toString()
            else -> ""
        }
    }

    private fun wireUiListeners() {
        discCombo.addActionListener { loadSelectedDiscIntoForm() }
        newDiscBtn.addActionListener { promptCreateNewDisc() }
        generationCombo.addActionListener { applyPresetSelectionsToFields() }
        linePresetCombo.addActionListener { applyPresetSelectionsToFields() }

        openYamlBtn.addActionListener {
            val discDir = materializeCurrentDiscDirectory() ?: return@addActionListener
            val existingYaml = discDir.resolve(YprProductYamlModel.PRODUCT_YAML_FILE_NAME)
            val yamlFile = if (existingYaml.isRegularFile()) {
                existingYaml
            } else {
                try {
                    saveFormToDiscYaml(discDir)
                } catch (ex: BusinessException) {
                    UapNotifications.warn(project, "保存 product.yaml 受阻", ex.message ?: "无法保存 product.yaml")
                    return@addActionListener
                }
            }
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(yamlFile)
            if (vf != null) {
                close(CANCEL_EXIT_CODE)
                FileEditorManager.getInstance(project).openFile(vf, true)
            }
        }
        openStandardXmlBtn.addActionListener {
            val discDir = materializeCurrentDiscDirectory() ?: return@addActionListener
            try {
                saveFormToDiscYaml(discDir)
            } catch (ex: BusinessException) {
                UapNotifications.warn(project, "保存 product.yaml 受阻", ex.message ?: "无法保存 product.yaml")
                return@addActionListener
            }
            val stdXml = try {
                ensureDiscStandardXml(discDir)
            } catch (ex: BusinessException) {
                UapNotifications.warn(project, "standard.xml 解析异常", ex.message ?: "请手工检查 standard.xml")
                discDir.resolve(YprProductYamlModel.STANDARD_DEPLOY_XML_REL)
            }
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(stdXml)
            if (vf != null) {
                close(CANCEL_EXIT_CODE)
                FileEditorManager.getInstance(project).openFile(vf, true)
            }
        }
        openOutputBtn.addActionListener {
            val outDir = selectedDiscPath()?.resolve("output") ?: return@addActionListener
            if (outDir.isDirectory()) {
                RevealFileAction.openDirectory(outDir.toFile())
            } else {
                UapNotifications.warn(project, "output 目录尚未生成", outDir.toString())
            }
        }
        buildModeCombo.addActionListener { updateModeFieldsState() }
        updateModeFieldsState()
    }

    private fun applyPresetSelectionsToFields() {
        if (suppressPresetSync) return
        val gen = generationCombo.selectedItem as? YprProductYamlModel.YprPlatformGeneration ?: return
        val line = linePresetCombo.selectedItem as? YprProductYamlModel.YprProductLinePreset ?: return

        productLineCodeField.text = line.code
        if (line == YprProductYamlModel.YprProductLinePreset.CUSTOM_DEV) {
            if (domainCloudField.text.isBlank()) domainCloudField.text = line.domainCloud
            if (domainField.text.isBlank()) domainField.text = line.domain
        }
        if (gen != YprProductYamlModel.YprPlatformGeneration.CUSTOM) {
            showVersionField.text = gen.buildShowVersion(line.code)
            needMultilangCheck.isSelected = gen.defaultNeedMultilang
        }
    }

    override fun createCenterPanel(): JComponent {
        val tabs = JBTabbedPane().apply {
            addTab("前后端制品与构建执行", buildExecutionAndModulesTab())
            addTab("产品盘配置 (V5 / V6 / product.yaml)", buildProductYamlTab())
            preferredSize = Dimension(JBUI.scale(760), JBUI.scale(470))
        }
        return panel {
            row("当前盘目录 (disks/)：") {
                cell(discCombo).align(AlignX.FILL).resizableColumn()
                cell(newDiscBtn)
                cell(openYamlBtn)
                cell(openStandardXmlBtn)
                cell(openOutputBtn)
            }
            row {
                cell(tabs).align(Align.FILL).resizableColumn()
            }.resizableRow()
        }
    }

    private fun buildExecutionAndModulesTab(): JComponent {
        val sorter = javax.swing.table.TableRowSorter(moduleTableModel)
        moduleCheckTable.table.rowSorter = sorter
        moduleFilter.emptyText.text = "按模块名、类型或路径筛选（不改变勾选）"
        moduleFilter.document.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: javax.swing.event.DocumentEvent) {
                val text = moduleFilter.text.trim()
                sorter.rowFilter = if (text.isBlank()) null else javax.swing.RowFilter.regexFilter(
                    "(?i)" + java.util.regex.Pattern.quote(text), 2, 3, 4
                )
                prefs["filter"] = text
            }
        })
        moduleFilter.text = prefs["filter"]
        val tableCard = moduleCheckTable.createTitledCard("选择要纳入本次制盘或补丁的前后端制品").apply {
            preferredSize = Dimension(JBUI.scale(720), JBUI.scale(215))
        }
        return panel {
            row { comment(buildStages.mapIndexed { i, name -> "${i + 1}. $name" }.joinToString(" → ")) }
            row { cell(moduleFilter).align(AlignX.FILL) }
            row {
                cell(tableCard).align(Align.FILL).resizableColumn()
            }.resizableRow()
            row {
                cell(rebuildArtifactsCheck)
            }
            row("脚本源目录：") {
                cell(scriptSourceDirField).align(AlignX.FILL)
                    .comment("可选：构建时自动将该目录下的标准脚本（db / 0270_iuap_metadata 等）同步归集至当前盘 scripts/")
            }
            group("制盘与补丁构建模式 (iuap-ypr-ctl)") {
                row("构建类型：") {
                    cell(buildModeCombo).align(AlignX.FILL)
                    label("补丁级别：")
                    cell(patchUsageCombo)
                }
                row("基线序列号/盘包名：") {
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
        group("平台版本代际与产品线预设（自动适配 V5 / V6 打包规则差异）") {
            row("旗舰版版本代际：") {
                cell(generationCombo).align(AlignX.FILL).resizableColumn()
                label("产品线分类：")
                cell(linePresetCombo)
            }
            row("展示版本 (showVersion)：") {
                cell(showVersionField).align(AlignX.FILL).resizableColumn()
                cell(needMultilangCheck)
            }
        }
        group("产品盘基础标识") {
            row("产品编码 (code)：") {
                cell(productCodeField).align(AlignX.FILL).resizableColumn()
                label("产品名称 (name)：")
                cell(productNameField).align(AlignX.FILL).resizableColumn()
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
                label("技术平台租户 ID (TenantId)：")
                cell(ymsTenantIdField).align(AlignX.FILL).resizableColumn()
            }
        }
    }

    override fun createActions(): Array<Action> {
        val saveOnlyAction = object : AbstractAction("仅保存配置") {
            override fun actionPerformed(e: ActionEvent?) {
                val validation = doValidate()
                if (validation != null) {
                    Messages.showWarningDialog(project, validation.message, "配置校验未通过")
                    return
                }
                val discDir = materializeCurrentDiscDirectory() ?: return
                BipProjectSettings.getInstance(project).state.yprScriptSourceDir = scriptSourceDirField.text.trim()
                try {
                    val saved = saveFormToDiscYaml(discDir)
                    val stdXml = ensureDiscStandardXml(discDir)
                    LocalFileSystem.getInstance().refreshAndFindFileByNioFile(saved)
                    LocalFileSystem.getInstance().refreshAndFindFileByNioFile(stdXml)
                    UapNotifications.info(project, "已保存 product.yaml 与 standard.xml", saved.toString())
                } catch (ex: BusinessException) {
                    Messages.showErrorDialog(project, ex.message ?: "保存制盘配置失败", "保存配置失败")
                }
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
        val verErr = YprProductYamlModel.validateVersionAndProductLine(
            showVersionField.text,
            productLineCodeField.text
        )
        if (verErr != null) {
            return ValidationInfo(verErr, showVersionField)
        }

        val mode = buildModeCombo.selectedItem as? YprCtlMavenResolver.YprBuildMode
            ?: YprCtlMavenResolver.YprBuildMode.PRODUCT_DISC
        val selectedCodes = collectSelectedCodes()
        if (mode != YprCtlMavenResolver.YprBuildMode.PRODUCT_DISC && selectedCodes.isEmpty()) {
            return ValidationInfo("构建补丁包时请至少勾选一个前后端模块")
        }
        if (mode == YprCtlMavenResolver.YprBuildMode.QP_PATCH && baselineSerialField.text.isNullOrBlank()) {
            return ValidationInfo("构建紧急 / QP 补丁包必须填写基线产品序列号或基线盘包名", baselineSerialField)
        }
        if (mode == YprCtlMavenResolver.YprBuildMode.APP_PATCH) {
            if (baselineVersionField.text.isNullOrBlank()) {
                return ValidationInfo("构建基线仓对比补丁必须填写基线版本号", baselineVersionField)
            }
            if (yprRepoDirField.text.isBlank()) {
                return ValidationInfo("构建基线仓对比补丁必须选择本地 YPR 基线仓目录", yprRepoDirField)
            }
        }
        val rawScriptSrc = scriptSourceDirField.text.trim()
        if (rawScriptSrc.isNotEmpty()) {
            val srcPath = runCatching { Paths.get(rawScriptSrc).toAbsolutePath().normalize() }.getOrNull()
            if (srcPath == null || !srcPath.isDirectory()) {
                return ValidationInfo("指定的脚本源目录不存在：$rawScriptSrc", scriptSourceDirField)
            }
            if (srcPath == workspaceRoot.toAbsolutePath().normalize()) {
                return ValidationInfo("脚本源目录不能直接选择工程根目录，请选择具体的 scripts 子目录", scriptSourceDirField)
            }
        }
        return null
    }

    override fun doOKAction() {
        val started = System.nanoTime()
        if (!BipProjectSdkHelper.ensureCompatibleProjectSdkOnEdt(project)) {
            return
        }
        val discDir = materializeCurrentDiscDirectory() ?: return
        val discName = discDir.fileName.toString()
        if (!YprArtifactCollector.tryAcquireDiscBuildLock(discDir)) {
            Messages.showWarningDialog(
                project,
                "产品盘 [$discName] 当前已有制盘或补丁构建任务正在运行，请等待当前任务完成后再启动新构建。",
                "产品盘正在构建中"
            )
            return
        }

        var stagingDiscRef: Path? = null
        val cleanedUp = java.util.concurrent.atomic.AtomicBoolean(false)
        val handedOffToChildProcess = java.util.concurrent.atomic.AtomicBoolean(false)
        val cleanupBuildWorkspace = {
            if (cleanedUp.compareAndSet(false, true)) {
                stagingDiscRef?.let { YonDevToolsPaths.deleteRecursivelyQuietly(it) }
                YprArtifactCollector.releaseDiscBuildLock(discDir)
            }
        }

        val scriptSourceDir: Path?
        val selectedUnits: List<PackagableUnit>
        val selectedCodes: List<String>
        val allKnownCodes: Set<String>
        val mode: YprCtlMavenResolver.YprBuildMode
        val strictPatchPrune: Boolean
        val shouldRebuild: Boolean
        val serialNum: String
        val baselineVer: String
        val yprRepo: Path?
        val usage: String
        val showVer: String
        val prodCode: String
        val prodName: String
        val runtimeConfigSnapshot: YprProductYamlModel.YprProductConfig
        val runtimeSecret: String
        try {
            scriptSourceDir = scriptSourceDirField.text.trim().takeIf { it.isNotEmpty() }?.let { Paths.get(it) }
            BipProjectSettings.getInstance(project).state.yprScriptSourceDir = scriptSourceDirField.text.trim()
            selectedUnits = collectSelectedUnits()
            selectedCodes = selectedUnits.map { it.code }
            allKnownCodes = YprArtifactCollector.computePrunableProductDiscModules(
                workspaceModuleCodes = units.map { it.code },
                declaredDependencies = loadedConfig.dependencies
            )
            mode = buildModeCombo.selectedItem as? YprCtlMavenResolver.YprBuildMode
                ?: YprCtlMavenResolver.YprBuildMode.PRODUCT_DISC
            strictPatchPrune = mode != YprCtlMavenResolver.YprBuildMode.PRODUCT_DISC
            shouldRebuild = rebuildArtifactsCheck.isSelected
            serialNum = baselineSerialField.text.trim()
            baselineVer = baselineVersionField.text.trim()
            yprRepo = yprRepoDirField.text.trim().takeIf { it.isNotEmpty() }?.let { Paths.get(it) }
            usage = (patchUsageCombo.selectedItem as? String).orEmpty().ifBlank { "EMERGENCY" }
            showVer = showVersionField.text.trim()

            val yamlPath = saveFormToDiscYaml(discDir)
            val stdXmlPath = ensureDiscStandardXml(discDir)
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(yamlPath)
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(stdXmlPath)
            prodCode = productCodeField.text.trim()
            prodName = productNameField.text.trim()
            runtimeConfigSnapshot = loadedConfig.deepCopy()
            runtimeSecret = BipCredentialStore.getAccessSecretForKey(
                project,
                runtimeConfigSnapshot.ymsConfig.ymsConsoleAccessKey
            ).trim()
            prefs["disc"] = discName
            prefs["mode"] = mode.name
            super.doOKAction()
        } catch (ex: BusinessException) {
            cleanupBuildWorkspace()
            Messages.showErrorDialog(project, ex.message ?: "保存制盘配置失败", "YPR 2/7 · 保存配置失败")
            return
        } catch (t: Throwable) {
            cleanupBuildWorkspace()
            throw t
        }

        val owner = project
        val retry = {
            YprDiscCenterDialog(owner).apply {
                discCombo.selectedItem = discName
                buildModeCombo.selectedItem = mode
                rebuildArtifactsCheck.isSelected = shouldRebuild
                baselineSerialField.text = serialNum
                baselineVersionField.text = baselineVer
                patchUsageCombo.selectedItem = usage
                yprRepoDirField.text = yprRepo?.toString().orEmpty()
                scriptSourceDirField.text = scriptSourceDir?.toString().orEmpty()
            }.show()
        }
        var stage = 1
        var context = ""
        fun failed(error: Throwable) {
            val detail = context.ifBlank { selectedCodes.take(6).joinToString() }
            val message = listOfNotNull(error.message ?: error.javaClass.simpleName,
                detail.takeIf { it.isNotBlank() }?.let { "上下文：$it" }).joinToString("\n")
            UapNotifications.exportFailed(owner, "YPR ${stageTitle(stage)} 失败 ($discName)",
                IllegalStateException(message, error), bip = true, runLog = stage == 6, retry = retry)
        }

        UapBackgroundTasks.run(
            project = project,
            title = "YPR · $discName",
            backgroundWork = { indicator ->
                try {
                    fun advance(step: Int) {
                        stage = step
                        indicator.text = stageTitle(step)
                        indicator.text2 = stageTitle(step)
                        indicator.isIndeterminate = false
                        indicator.fraction = (step - 1) / 7.0
                    }
                    advance(1)
                    val settingsXml = BipMavenSettingsService.ensureAndBindProjectMavenSettings(project, overwriteExisting = false)
                    val yprCtlJar = YprCtlMavenResolver.resolveYprCtlJar(project, indicator)
                    val isLegacyV1 = YprCtlMavenResolver.isLegacyV1YprCtlJar(yprCtlJar)
                    val kernelSummary = YprCtlMavenResolver.describeResolvedKernel(yprCtlJar)
                    indicator.text = "已选用制盘内核：$kernelSummary"
                    com.intellij.openapi.diagnostic.Logger.getInstance(YprDiscCenterDialog::class.java)
                        .info("YPR build [$mode] using kernel: $kernelSummary")

                    advance(2)
                    val stagingDiscDir = YprArtifactCollector.createIsolatedStagingDisc(
                        workspaceRoot = workspaceRoot,
                        sourceDiscDirectory = discDir,
                        runtimeConfig = runtimeConfigSnapshot,
                        runtimeAccessSecret = runtimeSecret,
                        baselineProductSerialNum = if (mode == YprCtlMavenResolver.YprBuildMode.QP_PATCH) serialNum else "",
                        selectedModuleCodes = selectedCodes,
                        legacyV1Jar = isLegacyV1
                    )
                    stagingDiscRef = stagingDiscDir

                    // Prune unselected packages ONLY in the isolated staging directory so existing artifacts
                    // in disks/<discName>/package/ are never destroyed on patch builds or build failures!
                    YprArtifactCollector.pruneUnselectedPackageDirs(
                        discDirectory = stagingDiscDir,
                        selectedModuleCodes = selectedCodes,
                        knownWorkspaceModuleCodes = allKnownCodes,
                        strictSelectedOnly = strictPatchPrune
                    )
                    val beList = selectedUnits.mapNotNull { it.backendModule }
                    val feList = selectedUnits.mapNotNull { it.frontendProject }
                    val sqlList = selectedUnits.mapNotNull { it.sqlModule }
                    val allowedSqlCodes = sqlList.map { it.moduleCode.trim() }.filter { it.isNotEmpty() }.toSet()

                    if (shouldRebuild && selectedUnits.isNotEmpty()) {
                        YprArtifactCollector.stageSelectedArtifacts(
                            project = project,
                            discDirectory = stagingDiscDir,
                            backendModules = beList,
                            frontendProjects = feList,
                            workspaceRoot = workspaceRoot,
                            indicator = indicator,
                            scriptSourceDirectory = scriptSourceDir,
                            sqlModules = sqlList,
                            legacyV1Jar = isLegacyV1,
                            onStage = ::advance
                        )
                    } else {
                        advance(5)
                        if (sqlList.isNotEmpty()) {
                            YprArtifactCollector.stageSqlScriptModules(sqlList, stagingDiscDir, isLegacyV1)
                        }
                        beList.forEach { ms ->
                            YprArtifactCollector.stageBackendModulePackageDbScripts(ms, stagingDiscDir, isLegacyV1)
                        }
                        if (scriptSourceDir != null) {
                            YprArtifactCollector.syncExternalScriptSourceToDisc(
                                scriptSourceDir,
                                stagingDiscDir,
                                workspaceRoot,
                                allowedSqlCodes,
                                isLegacyV1
                            )
                        }
                        YprArtifactCollector.prefetchDiscYmsJson(project, stagingDiscDir, selectedCodes, indicator)
                        YprArtifactCollector.purgeDsStoreFiles(stagingDiscDir.resolve("package"))
                        YprArtifactCollector.purgeDsStoreFiles(stagingDiscDir.resolve("scripts"))
                    }

                    // Final verification: ensure external script sources or side effects did not introduce unselected modules
                    YprArtifactCollector.pruneUnselectedPackageDirs(
                        discDirectory = stagingDiscDir,
                        selectedModuleCodes = selectedCodes,
                        knownWorkspaceModuleCodes = allKnownCodes,
                        strictSelectedOnly = strictPatchPrune
                    )

                    val req = YprCtlMavenResolver.YprCtlRequest(
                        mode = mode,
                        discDirectory = stagingDiscDir,
                        settingsXmlPath = settingsXml,
                        modules = selectedCodes,
                        baselineProductSerialNum = serialNum,
                        baselineVersion = baselineVer,
                        localYprRepoPath = yprRepo,
                        productCode = prodCode,
                        productName = prodName,
                        patchUsage = usage,
                        showVersion = showVer
                    )
                    val stagingOutDir = stagingDiscDir.resolve("output")
                    val beforeSnapshot = YprCtlMavenResolver.snapshotOutputArchives(stagingOutDir)
                    Triple(
                        YprCtlMavenResolver.buildJavaExecutionCommandLine(project, yprCtlJar, req),
                        beforeSnapshot,
                        stagingDiscDir
                    )
                } catch (t: Throwable) {
                    if (stage in 3..4) context = indicator.text.orEmpty()
                    cleanupBuildWorkspace()
                    throw t
                }
            },
            onSuccess = { (javaCmd, beforeSnapshot, stagingDiscDir) ->
                val stagingOutDir = stagingDiscDir.resolve("output")
                val realOutDir = discDir.resolve("output")
                try {
                    stage = 6
                    handedOffToChildProcess.set(true)
                    BipProcessConsoleRunner.runInRunToolWindowWithProcessOutcome(
                        project = project,
                        tabTitle = "YonBIP YPR ${stageTitle(6)} · ${mode.name} ($discName / $showVer)",
                        commandLine = javaCmd
                    ) { outcome ->
                        val verification = YprCtlMavenResolver.verifyBuildOutcome(
                            exitCode = outcome.exitCode,
                            outputDirectory = stagingOutDir,
                            beforeSnapshot = beforeSnapshot,
                            terminationKind = outcome.terminationKind
                        )
                        if (!verification.success) {
                            val stillAliveInBackground = outcome.osProcess?.isAlive == true
                            BipProcessConsoleRunner.runCleanupWhenProcessExits(outcome.osProcess, project) {
                                cleanupBuildWorkspace()
                            }
                            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(realOutDir)?.refresh(true, true)
                            if (outcome.isCancelledOrDetached) {
                                val detailMsg = if (outcome.terminationKind == BipProcessConsoleRunner.TerminationKind.DETACHED && stillAliveInBackground) {
                                    "${verification.failureReason}；后台制盘子进程仍在运行，暂存目录与构建锁将在该进程实际退出后自动清理释放"
                                } else {
                                    verification.failureReason
                                }
                                UapNotifications.warn(
                                    project,
                                    "旗舰版 YPR 构建已中止 ($discName)",
                                    detailMsg
                                )
                            } else {
                                if (outcome.exitCode == 0) stage = 7
                                failed(IllegalStateException(verification.failureReason))
                            }
                            return@runInRunToolWindowWithProcessOutcome
                        }
                        stage = 7
                        UapBackgroundTasks.run(
                            project = project,
                            title = "YPR ${stageTitle(stage)} · $discName",
                            backgroundWork = { postIndicator ->
                                try {
                                    val archives = YprArtifactCollector.normalizeAndPublishStagedBuild(
                                        producedArchivesInStaging = verification.producedArchives,
                                        stagingDiscDir = stagingDiscDir,
                                        sourceDiscDirectory = discDir,
                                        selectedModuleCodes = selectedCodes,
                                        indicator = postIndicator,
                                        syncScriptsAndYmsCache = true
                                    )
                                    archives to UapNotifications.exportStats(started, archives.sumOf { it.toFile().length() })
                                } finally {
                                    cleanupBuildWorkspace()
                                }
                            },
                            onSuccess = { (publishedArchives, stats) ->
                                LocalFileSystem.getInstance().refreshAndFindFileByNioFile(realOutDir)?.refresh(true, true)
                                val primaryArchive = publishedArchives.first()
                                val archiveNames = publishedArchives.joinToString(", ") { it.fileName.toString() }
                                UapNotifications.notifyFileExported(
                                    project,
                                    "旗舰版 YPR 构建成功 ($discName)",
                                    "目标版本: $showVer  |  已生成: $archiveNames · $stats",
                                    primaryArchive.toFile()
                                )
                            },
                            onCanceled = {
                                cleanupBuildWorkspace()
                                UapNotifications.warn(
                                    project,
                                    "已取消出盘归档后处理 ($discName)",
                                    "归档发布已在写回前取消，源产品盘现有产物保持不变"
                                )
                            },
                            onFailure = ::failed,
                            onFinally = { cleanupBuildWorkspace() }
                        )
                    }
                } catch (e: Throwable) {
                    cleanupBuildWorkspace()
                    failed(e)
                }
            },
            onCanceled = { cleanupBuildWorkspace() },
            onFailure = ::failed,
            onFinally = {
                // Guarantees lock & secret-bearing staging dir are cleaned up even if Project was closed before onSuccess ran!
                if (!handedOffToChildProcess.get()) {
                    cleanupBuildWorkspace()
                }
            }
        )
    }

    private fun promptCreateNewDisc() {
        val rawName = Messages.showInputDialog(
            project,
            "请输入新产品盘目录名称（将创建在 disks/<名称>/ 下，按 c-/p-/i- 前缀自动匹配产品线）：",
            "新建旗舰版产品盘目录",
            Messages.getQuestionIcon()
        )?.trim().orEmpty()
        if (rawName.isEmpty()) return
        val safeName = YprProductYamlModel.sanitizeDiscName(rawName)
        if (safeName.isEmpty()) {
            Messages.showWarningDialog(
                project,
                "产品盘目录名称不合法（禁止为 '.' 或 '..'，且只能包含字母、数字、点、下划线与连字符）。",
                "无效的产品盘名称"
            )
            return
        }
        YprProductYamlModel.ensureDiscLayout(
            workspaceRoot = workspaceRoot,
            discName = safeName,
            defaultConfigSupplier = { createDefaultProductConfig(safeName) }
        )

        val all = YprProductYamlModel.listDiscNames(workspaceRoot)
        discCombo.model = DefaultComboBoxModel(all.toTypedArray())
        discCombo.selectedItem = safeName
        loadSelectedDiscIntoForm()
    }

    private fun selectedDiscName(): String =
        (discCombo.selectedItem as? String)?.trim().orEmpty()

    private fun selectedDiscPath(): Path? {
        val name = selectedDiscName()
        if (name.isEmpty()) return null
        return runCatching { YprProductYamlModel.resolveSafeDiscDirectory(workspaceRoot, name) }.getOrNull()
    }

    private fun materializeCurrentDiscDirectory(): Path? {
        val name = selectedDiscName()
        if (name.isEmpty()) return null
        return YprProductYamlModel.ensureDiscLayout(
            workspaceRoot = workspaceRoot,
            discName = name,
            defaultConfigSupplier = { createDefaultProductConfig(name) }
        )
    }

    private fun createDefaultProductConfig(discName: String): YprProductYamlModel.YprProductConfig {
        val bipSettings = BipProjectSettings.getInstance(project)
        val state = bipSettings.state
        val cfg = YprProductYamlModel.createPresetDiscConfig(discName, project.name)
        cfg.ymsConfig = YprProductYamlModel.YprYmsConfig(
            ymsConsoleUrl = bipSettings.effectiveYmsCloudOrigin().ifBlank { bipSettings.effectiveWorkbenchOrigin() },
            ymsConsoleEnv = state.envCode.ifBlank { "dev" },
            ymsConsoleAccessKey = state.accessKey,
            ymsConsoleAccessSecret = "",
            authenticationMethod = "AKAS"
        )
        return cfg
    }

    private fun loadSelectedDiscIntoForm() {
        val discName = selectedDiscName()
        if (discName.isEmpty()) return
        val cfg = try {
            YprProductYamlModel.previewDiscConfig(workspaceRoot, discName) {
                createDefaultProductConfig(discName)
            }
        } catch (e: Exception) {
            UapNotifications.warn(
                project,
                "解析 product.yaml 异常，已回退默认配置 ($discName)",
                e.message ?: e.javaClass.simpleName
            )
            createDefaultProductConfig(discName)
        }
        loadedConfig = cfg

        val bipSettings = BipProjectSettings.getInstance(project)
        val detectedLine = YprProductYamlModel.YprProductLinePreset.fromCode(
            cfg.productLineCode,
            fallbackFromDiscCode = cfg.code
        )
        val detectedGen = YprProductYamlModel.YprPlatformGeneration.detectFromShowVersion(cfg.showVersion)

        suppressPresetSync = true
        try {
            linePresetCombo.selectedItem = detectedLine
            generationCombo.selectedItem = detectedGen
            productCodeField.text = cfg.code.ifBlank { discName }
            productNameField.text = cfg.name.ifBlank { productCodeField.text }
            showVersionField.text = cfg.showVersion.ifBlank { detectedGen.buildShowVersion(detectedLine.code) }
            needMultilangCheck.isSelected = cfg.needMultilang
            descriptionField.text = cfg.description.ifBlank { productNameField.text }
            productLineCodeField.text = cfg.productLineCode.ifBlank { detectedLine.code }
            domainCloudField.text = cfg.domainCloud.ifBlank { detectedLine.domainCloud }
            domainField.text = cfg.domain.ifBlank { detectedLine.domain }
            ymsConsoleUrlField.text = cfg.ymsConfig.ymsConsoleUrl.ifBlank {
                bipSettings.effectiveYmsCloudOrigin().ifBlank { bipSettings.effectiveWorkbenchOrigin() }
            }
            ymsConsoleEnvField.text = cfg.ymsConfig.ymsConsoleEnv.ifBlank { bipSettings.state.envCode.ifBlank { "dev" } }
            ymsTenantIdField.text = cfg.ymsConfig.ymsConsoleTenantId
        } finally {
            suppressPresetSync = false
        }

        refreshTableChecksFromConfig()
    }

    private fun saveFormToDiscYaml(discDir: Path): Path {
        val bipSettings = BipProjectSettings.getInstance(project)
        val selectedLine = YprProductYamlModel.YprProductLinePreset.fromCode(
            productLineCodeField.text.trim(),
            fallbackFromDiscCode = productCodeField.text.trim()
        )
        loadedConfig.code = productCodeField.text.trim()
        loadedConfig.name = productNameField.text.trim()
        loadedConfig.showVersion = showVersionField.text.trim()
        loadedConfig.needMultilang = needMultilangCheck.isSelected
        loadedConfig.description = descriptionField.text.trim().ifBlank { loadedConfig.name }
        loadedConfig.productLineCode = productLineCodeField.text.trim().ifBlank { selectedLine.code }
        loadedConfig.productLine = selectedLine.lineName
        loadedConfig.domainCloud = domainCloudField.text.trim()
        if (loadedConfig.domainCloud == "udm-domain" && loadedConfig.domainCloudName.isBlank()) {
            loadedConfig.domainCloudName = "客开领域"
        }
        loadedConfig.domain = domainField.text.trim()
        if (loadedConfig.domain == "udm" && loadedConfig.domainName.isBlank()) {
            loadedConfig.domainName = "客开产品"
        }
        loadedConfig.ymsConfig.ymsConsoleUrl = ymsConsoleUrlField.text.trim()
        loadedConfig.ymsConfig.ymsConsoleEnv = ymsConsoleEnvField.text.trim().ifBlank { "dev" }
        loadedConfig.ymsConfig.ymsConsoleTenantId = ymsTenantIdField.text.trim()
        if (loadedConfig.ymsConfig.ymsConsoleAccessKey.isBlank()) {
            loadedConfig.ymsConfig.ymsConsoleAccessKey = bipSettings.state.accessKey.trim()
        }
        loadedConfig.ymsConfig.ymsConsoleAccessSecret = ""
        if (loadedConfig.ymsConfig.authenticationMethod.isBlank()) {
            loadedConfig.ymsConfig.authenticationMethod = "AKAS"
        }

        val selectedCodes = collectSelectedCodes()
        val allWorkspaceCodes = units.map { it.code }
        if (selectedCodes.isNotEmpty() || allWorkspaceCodes.isNotEmpty()) {
            YprProductYamlModel.mergeSelectedModulesIntoDependencies(
                loadedConfig,
                selectedCodes,
                allWorkspaceCodes
            )
        }
        val existingPlaintextSecret = YprProductYamlModel.findPlaintextSecretInDiscYaml(discDir)
        val allowOverwriteExistingSecret = if (existingPlaintextSecret == null) {
            false
        } else {
            val fileAk = existingPlaintextSecret.first.trim()
            val storedForKey = if (fileAk.isNotEmpty()) {
                BipCredentialStore.getAccessSecretForKey(project, fileAk)
            } else {
                ""
            }
            val storedActive = if (fileAk.isEmpty()) {
                BipCredentialStore.getAccessSecret(project)
            } else {
                ""
            }
            canSafelyClearPlaintextSecret(
                existingPlaintextSecret = existingPlaintextSecret,
                storedSecretForFileAk = storedForKey,
                storedActiveSecret = storedActive
            )
        }
        return YprProductYamlModel.saveDiscConfig(
            discDir = discDir,
            config = loadedConfig,
            includeSecrets = false,
            allowOverwriteExistingPlaintextSecret = allowOverwriteExistingSecret
        )
    }

    private fun ensureDiscStandardXml(discDir: Path): Path {
        val selectedUnits = collectSelectedUnits()
        val backendCodes = selectedUnits.filter { it.backendModule != null }.map { it.code }
        val nonSqlNonFeFallback = loadedConfig.dependencies.map { it.code }
            .filter { code -> !code.endsWith("-scripts") && !code.endsWith("-fe") && !code.startsWith("ynf-") }
        val targetCodes = backendCodes
            .ifEmpty { nonSqlNonFeFallback }
            .ifEmpty { listOf(productCodeField.text.trim().ifBlank { discDir.fileName.toString() }) }
        return YprProductYamlModel.ensureStandardDeploymentXml(discDir, targetCodes, showVersionField.text.trim())
    }

    private fun scanWorkspaceUnits() {
        moduleCheckTable.setBusy(true)
        UapBackgroundTasks.runModalSafe(
            project = project,
            isDisposedCheck = { isDisposed },
            onUiRestore = { moduleCheckTable.setBusy(false) },
            backgroundWork = {
                val beScan = YmsWorkspaceScanner.scan(workspaceRoot)
                val feList = BipFrontendProjectScanner.scanWorkspace(workspaceRoot)
                val sqlList = BipSqlModuleScanner.scanWorkspace(workspaceRoot)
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
                    val code = fe.moduleCode.ifBlank { fe.name }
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
                for (sqlMod in sqlList) {
                    val rel = runCatching { workspaceRoot.relativize(sqlMod.moduleDir).toString() }
                        .getOrDefault(sqlMod.moduleDir.fileName.toString())
                    result.add(
                        PackagableUnit(
                            code = sqlMod.moduleCode,
                            kindLabel = "引擎脚本模块 (SQL)",
                            relativeDir = rel.ifEmpty { "." },
                            sqlModule = sqlMod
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
        val hasAnyDeclared = loadedConfig.dependencies.isNotEmpty()
        val enabledCodes = loadedConfig.dependencies.filter { it.installFlag }.map { it.code }.toSet()
        val rows = units.mapIndexed { index, unit ->
            val checked = if (!hasAnyDeclared) true else unit.code in enabledCodes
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

    override fun getDimensionServiceKey(): String = "yon.devtools.bip.ypr.disc.dialog"

    companion object {
        @JvmStatic
        fun canSafelyClearPlaintextSecret(
            existingPlaintextSecret: Pair<String, String>?,
            storedSecretForFileAk: String,
            storedActiveSecret: String
        ): Boolean {
            if (existingPlaintextSecret == null) return false
            val fileAk = existingPlaintextSecret.first.trim()
            val fileSecret = existingPlaintextSecret.second.trim()
            if (fileSecret.isEmpty()) return false
            return if (fileAk.isNotEmpty()) {
                storedSecretForFileAk.trim().isNotEmpty()
            } else {
                val active = storedActiveSecret.trim()
                active.isNotEmpty() && active == fileSecret
            }
        }
    }
}
