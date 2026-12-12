package com.tanner.bip.script.ui

import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.tanner.base.YonDevToolsPaths
import com.tanner.bip.config.BipProjectSettings
import com.tanner.bip.script.EngineScriptDownloader
import com.tanner.bip.script.PlatformWebScriptExporter
import com.tanner.bip.yms.YmsWorkspaceScanner
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications
import com.tanner.ui.UapUiComponents
import java.awt.Dimension
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import javax.swing.JComponent
import javax.swing.event.DocumentEvent
import kotlin.io.path.exists
import kotlin.io.path.isDirectory

class BipScriptDownloadDialog(private val project: Project) : DialogWrapper(project, true) {

    private val workspaceRoot: Path = Paths.get(project.basePath ?: ".")
    private val bipSettings = BipProjectSettings.getInstance(project)
    private val tabbedPane = JBTabbedPane()

    // Tab 1: Engine Scripts (Official YonCode layout -> defaults to <project>/<pkgCode>-scripts)
    private val detectedPkgCode = EngineScriptDownloader.detectProjectCode(workspaceRoot).orEmpty()
    private var lastAutoEngineDir: String =
        EngineScriptDownloader.defaultEngineScriptModuleDir(workspaceRoot, detectedPkgCode).toString()
    private val enginePkgCodeField = JBTextField(detectedPkgCode).apply {
        emptyText.text = "例如 yonbip-fi-demo（自动识别自 yonbuilder.json）"
    }
    private val engineOutDirField = UapUiComponents.createDirectoryBrowseField(
        project = project,
        chooserTitle = "选择引擎脚本模块解压目录（官方标准为 <工程根目录>/<pkgCode>-scripts）",
        emptyText = "默认解压到 <工程根目录>/<pkgCode>-scripts"
    ).apply {
        text = EngineScriptDownloader.resolveInitialEngineOutputDir(
            workspaceRoot,
            detectedPkgCode,
            bipSettings.state.lastEngineScriptDir
        ).toString()
    }

    // Tab 2: UIMeta Mongo Zip (standalone zip -> defaults to ~/Desktop)
    private val detectedServices = YmsWorkspaceScanner.scan(workspaceRoot).microservices.map { it.moduleName }
    private val uiDomainCombo = ComboBox(detectedServices.toTypedArray()).apply {
        isEditable = true
        if (detectedServices.isNotEmpty()) {
            selectedItem = detectedServices.first()
        }
    }
    private val ypdBillArea = JBTextArea(4, 48).apply {
        lineWrap = true
        emptyText.text = "多个 YPD 单据编码可用逗号或换行分隔，例如：voucher_card, voucher_list"
    }
    private val ynfBillArea = JBTextArea(3, 48).apply {
        lineWrap = true
        emptyText.text = "多个 YNF 原生单据编码可用逗号或换行分隔（可选）"
    }
    private val uiMetaOutDirField = UapUiComponents.createDirectoryBrowseField(
        project = project,
        chooserTitle = "选择 UIMeta 脚本压缩包保存目录"
    ).apply {
        text = YonDevToolsPaths.resolveDefaultExportDir(bipSettings.state.lastUiMetaExportDir).toString()
    }

    // Tab 3: Metadata Component (0270_iuap_metadata -> YPR directory layout -> defaults to <project>/scripts)
    private val metadataUriArea = JBTextArea(5, 48).apply {
        lineWrap = true
        emptyText.text = "输入一个或多个元数据组件 URI（逗号或换行分隔）"
    }
    private val metadataSecretField = JBTextField().apply {
        emptyText.text = "可选组件导出密钥 (secret)"
    }
    private val metadataOutDirField = UapUiComponents.createDirectoryBrowseField(
        project = project,
        chooserTitle = "选择元数据脚本输出根目录（自动落盘至子目录 0270_iuap_metadata）"
    ).apply {
        val saved = bipSettings.state.lastMetadataExportDir.trim()
        text = if (saved.isNotEmpty()) saved else YonDevToolsPaths.defaultScriptsDir(workspaceRoot).toString()
    }

    // Tab 4: General Web Rule Preset Data (standalone JSON -> defaults to ~/Desktop/preset-query-result.json)
    private val webQueryJsonArea = JBTextArea(8, 48).apply {
        font = JBUI.Fonts.create("JetBrains Mono", 12)
        text = DEFAULT_WEB_QUERY_TEMPLATE
    }
    private val webQueryOutFileField = JBTextField(
        YonDevToolsPaths.resolveDefaultExportFile(
            bipSettings.state.lastWebQueryExportFile,
            "preset-query-result.json"
        ).toString()
    )

    init {
        title = "YonBIP 旗舰版 — 平台脚本与元数据下载抽取中心"
        setOKButtonText("下载 / 导出")
        enginePkgCodeField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                val currentOut = engineOutDirField.text.trim()
                val fallbackScripts = YonDevToolsPaths.defaultScriptsDir(workspaceRoot).toString()
                if (currentOut.isEmpty() || currentOut == lastAutoEngineDir || currentOut == fallbackScripts) {
                    val nextAuto = EngineScriptDownloader.defaultEngineScriptModuleDir(
                        workspaceRoot,
                        enginePkgCodeField.text
                    ).toString()
                    lastAutoEngineDir = nextAuto
                    engineOutDirField.text = nextAuto
                }
            }
        })
        init()
    }

    override fun createCenterPanel(): JComponent {
        tabbedPane.addTab("YonBuilder 引擎脚本", buildEngineTab())
        tabbedPane.addTab("UIMeta 单据模板 (YPD/YNF)", buildUiMetaTab())
        tabbedPane.addTab("元数据组件 (0270_iuap_metadata)", buildMetadataTab())
        tabbedPane.addTab("预置数据规则抽取", buildWebQueryTab())
        tabbedPane.preferredSize = Dimension(JBUI.scale(680), JBUI.scale(380))
        return tabbedPane
    }

    private fun buildEngineTab(): JComponent = panel {
        group("通道 1：YonBuilder 应用引擎全量脚本包") {
            row("应用工程编码 (pkgCode)：") {
                cell(enginePkgCodeField).align(AlignX.FILL)
                    .comment("自动读取工程内 yonbuilder.json 的 pkgCode / code 字段；对齐官方 YonCode 走工作台会话 Cookie (yht_access_token) 下载")
            }
            row("解压目标目录：") {
                cell(engineOutDirField).align(AlignX.FILL)
                    .comment("对齐官方 YonCode 默认解压至 <工程根目录>/<pkgCode>-scripts（含 module.xml 与 scripts/db/），制盘中心自动作为 SQL 制品模块识别归集")
            }
        }
    }

    private fun buildUiMetaTab(): JComponent = panel {
        group("通道 2：UIMeta (YPD / YNF) 单据模板 Mongo 压缩包导出") {
            row("所属微服务编码 (ownDomain)：") {
                cell(uiDomainCombo).align(AlignX.FILL)
            }
            row("YPD 单据编码列表：") {
                cell(JBScrollPane(ypdBillArea)).align(Align.FILL).resizableColumn()
            }.resizableRow()
            row("YNF 单据编码列表：") {
                cell(JBScrollPane(ynfBillArea)).align(AlignX.FILL)
            }
            row("保存目录：") {
                cell(uiMetaOutDirField).align(AlignX.FILL)
                    .comment("自动从联调 Chrome (CDP) 读取登录会话 Cookie，无需重复粘贴 Token")
            }
        }
    }

    private fun buildMetadataTab(): JComponent = panel {
        group("通道 3：平台元数据组件脚本批量下载") {
            row("组件 URI 列表：") {
                cell(JBScrollPane(metadataUriArea)).align(Align.FILL).resizableColumn()
            }.resizableRow()
            row("组件密钥 (secret)：") {
                cell(metadataSecretField).align(AlignX.FILL)
            }
            row("输出根目录：") {
                cell(metadataOutDirField).align(AlignX.FILL)
                    .comment("文件将保存至该目录下的 0270_iuap_metadata/ 标准子目录，与制盘脚本目录结构一致")
            }
        }
    }

    private fun buildWebQueryTab(): JComponent = panel {
        group("通道 4：网页预置数据规则抽取 (iuap-apcom-migration/script/queryResult)") {
            row("WebRequest JSON：") {
                cell(JBScrollPane(webQueryJsonArea)).align(Align.FILL).resizableColumn()
            }.resizableRow()
            row("保存文件路径：") {
                cell(webQueryOutFileField).align(AlignX.FILL)
            }
        }
    }

    public override fun doValidate(): ValidationInfo? {
        return when (tabbedPane.selectedIndex) {
            0 -> {
                val outPath = runCatching { Paths.get(engineOutDirField.text.trim()).toAbsolutePath().normalize() }.getOrNull()
                val normRoot = workspaceRoot.toAbsolutePath().normalize()
                if (enginePkgCodeField.text.isNullOrBlank()) {
                    ValidationInfo("请填写应用工程编码 (pkgCode)", enginePkgCodeField)
                } else if (engineOutDirField.text.isBlank() || outPath == null) {
                    ValidationInfo("请选择解压目标目录", engineOutDirField)
                } else if (outPath == normRoot) {
                    ValidationInfo("解压目标目录不能直接为工程根目录，请选择 scripts 子目录", engineOutDirField)
                } else {
                    null
                }
            }
            1 -> {
                val domain = (uiDomainCombo.editor.item ?: uiDomainCombo.selectedItem)?.toString()?.trim().orEmpty()
                val ypd = PlatformWebScriptExporter.splitMultiValueInput(ypdBillArea.text)
                val ynf = PlatformWebScriptExporter.splitMultiValueInput(ynfBillArea.text)
                if (domain.isEmpty()) {
                    ValidationInfo("请填写所属微服务编码 (ownDomain)", uiDomainCombo)
                } else if (ypd.isEmpty() && ynf.isEmpty()) {
                    ValidationInfo("请至少输入一个 YPD 或 YNF 单据编码", ypdBillArea)
                } else if (uiMetaOutDirField.text.isBlank()) {
                    ValidationInfo("请选择 UIMeta 压缩包保存目录", uiMetaOutDirField)
                } else {
                    null
                }
            }
            2 -> {
                val uris = PlatformWebScriptExporter.splitMultiValueInput(metadataUriArea.text)
                if (uris.isEmpty()) {
                    ValidationInfo("请输入至少一个元数据组件 URI", metadataUriArea)
                } else if (metadataOutDirField.text.isBlank()) {
                    ValidationInfo("请选择元数据脚本输出根目录", metadataOutDirField)
                } else {
                    null
                }
            }
            3 -> {
                if (webQueryJsonArea.text.isNullOrBlank()) {
                    ValidationInfo("请输入查询规则 JSON 请求体", webQueryJsonArea)
                } else if (webQueryOutFileField.text.isNullOrBlank()) {
                    ValidationInfo("请填写结果输出文件路径", webQueryOutFileField)
                } else {
                    null
                }
            }
            else -> null
        }
    }

    override fun doOKAction() {
        when (tabbedPane.selectedIndex) {
            0 -> runEngineDownload()
            1 -> runUiMetaExport()
            2 -> runMetadataDownload()
            3 -> runWebQueryExport()
        }
    }

    private fun runEngineDownload() {
        val pkgCode = enginePkgCodeField.text.trim()
        val targetDir = Paths.get(engineOutDirField.text.trim())
        val alreadyExists = isNonEmptyDirectory(targetDir)
        if (alreadyExists) {
            val confirm = Messages.showYesNoDialog(
                project,
                "脚本模块目录已存在：\n$targetDir\n此操作将删除原目录中的旧快照并重新下载解压，本地未备份的脚本修改将丢失，是否继续？",
                "确认重新下载引擎脚本模块",
                "删除并重新下载",
                "取消",
                Messages.getQuestionIcon()
            )
            if (confirm != Messages.YES) return
        }
        bipSettings.state.lastEngineScriptDir = targetDir.toString()
        close(OK_EXIT_CODE)
        UapBackgroundTasks.run(
            project = project,
            title = "正在下载并解压 YonBuilder 应用引擎脚本 ($pkgCode)…",
            backgroundWork = {
                EngineScriptDownloader.downloadAndExtract(project, pkgCode, targetDir, cleanExistingTarget = alreadyExists)
            },
            onSuccess = { count ->
                UapNotifications.info(project, "引擎脚本下载完成", "共解压 $count 个脚本文件至 $targetDir")
                RevealFileAction.openDirectory(targetDir.toFile())
            },
            errorNotificationTitle = "下载引擎脚本失败"
        )
    }

    private fun runUiMetaExport() {
        val domain = (uiDomainCombo.editor.item ?: uiDomainCombo.selectedItem)?.toString()?.trim().orEmpty()
        val ypd = PlatformWebScriptExporter.splitMultiValueInput(ypdBillArea.text)
        val ynf = PlatformWebScriptExporter.splitMultiValueInput(ynfBillArea.text)
        val outDir = Paths.get(uiMetaOutDirField.text.trim())
        bipSettings.state.lastUiMetaExportDir = outDir.toString()
        close(OK_EXIT_CODE)
        UapBackgroundTasks.run(
            project = project,
            title = "正在导出 UIMeta 单据模板 Mongo 压缩包 ($domain)…",
            backgroundWork = {
                PlatformWebScriptExporter.exportUiMetaMongoZip(project, domain, ypd, ynf, outDir)
            },
            onSuccess = { savedZip ->
                UapNotifications.notifyFileExported(project, "UIMeta 单据模板导出成功", "已保存至 $savedZip", savedZip.toFile())
                RevealFileAction.openFile(savedZip.toFile())
            },
            errorNotificationTitle = "导出 UIMeta 单据模板失败"
        )
    }

    private fun runMetadataDownload() {
        val uris = PlatformWebScriptExporter.splitMultiValueInput(metadataUriArea.text)
        val secret = metadataSecretField.text.trim()
        val outDir = Paths.get(metadataOutDirField.text.trim())
        bipSettings.state.lastMetadataExportDir = outDir.toString()
        close(OK_EXIT_CODE)
        UapBackgroundTasks.run(
            project = project,
            title = "正在批量下载平台元数据组件 (${uris.size} 项)…",
            backgroundWork = {
                PlatformWebScriptExporter.downloadMetadataComponents(project, uris, secret, outDir)
            },
            onSuccess = { files ->
                val targetFolder = outDir.resolve(PlatformWebScriptExporter.METADATA_SUBDIR_NAME)
                UapNotifications.info(project, "元数据组件下载完成", "已落盘 ${files.size} 个文件至 $targetFolder")
                RevealFileAction.openDirectory(targetFolder.toFile())
            },
            errorNotificationTitle = "下载元数据组件失败"
        )
    }

    private fun runWebQueryExport() {
        val reqJson = webQueryJsonArea.text.trim()
        val outFile = Paths.get(webQueryOutFileField.text.trim())
        bipSettings.state.lastWebQueryExportFile = outFile.toString()
        close(OK_EXIT_CODE)
        UapBackgroundTasks.run(
            project = project,
            title = "正在执行平台预置数据规则抽取…",
            backgroundWork = {
                PlatformWebScriptExporter.exportWebQueryResult(project, reqJson, outFile)
            },
            onSuccess = { saved ->
                UapNotifications.info(project, "预置数据抽取完成", "结果已保存至 $saved")
                RevealFileAction.openFile(saved.toFile())
            },
            errorNotificationTitle = "预置数据规则抽取失败"
        )
    }

    private fun isNonEmptyDirectory(dir: Path): Boolean {
        if (!dir.exists() || !dir.isDirectory()) return false
        return runCatching {
            Files.list(dir).use { it.findAny().isPresent }
        }.getOrDefault(false)
    }

    override fun getDimensionServiceKey(): String = "yon.devtools.bip.script.download.dialog"

    companion object {
        private val DEFAULT_WEB_QUERY_TEMPLATE = """
            {
              "queryInfoList": [
                {
                  "tableName": "iuap_apcom_example",
                  "condition": "1=1"
                }
              ]
            }
        """.trimIndent()
    }
}
