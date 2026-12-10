package com.tanner.module

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.COLUMNS_LARGE
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.tanner.base.ConfigureFileUtil
import com.tanner.base.ProjectManager
import com.tanner.ui.UapNotifications
import java.io.File
import java.text.MessageFormat
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.event.DocumentEvent

class NewModuleDialog(private val event: AnActionEvent) : DialogWrapper(event.project) {

    private val namePattern = Regex("[\\p{L}\\p{N}._-]+")
    private val moduleNameField = JBTextField()
    private val ncModuleNameField = JBTextField()
    private val locationField = TextFieldWithBrowseButton()
    private var ncNameManuallyEdited = false
    private var syncingNcName = false
    private var pathPreviewComment: JEditorPane? = null
    private val centerPanel: DialogPanel

    init {
        val project = event.project
        val selectedFile = event.getData(CommonDataKeys.VIRTUAL_FILE)
        val initialLocation = when {
            selectedFile == null -> project?.basePath.orEmpty()
            selectedFile.isDirectory -> selectedFile.path
            else -> selectedFile.parent?.path ?: project?.basePath.orEmpty()
        }
        locationField.text = FileUtil.toSystemDependentName(initialLocation)
        locationField.addActionListener {
            val descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor()
                .withTitle("选择模块存放目录")
            val initialVf = LocalFileSystem.getInstance().findFileByIoFile(File(locationField.text))
            val chosen = FileChooser.chooseFile(descriptor, project, initialVf)
            if (chosen != null) {
                locationField.text = FileUtil.toSystemDependentName(chosen.path)
            }
        }

        moduleNameField.emptyText.text = "例如：uapbd_ext"
        ncModuleNameField.emptyText.text = "写入 META-INF/module.xml 的 name 属性"

        centerPanel = panel {
            row("模块名称：") {
                cell(moduleNameField)
                    .columns(COLUMNS_LARGE)
                    .align(AlignX.FILL)
                    .focused()
                    .validationOnInput { validateIdentifier(it.text, "模块名称") }
                    .validationOnApply { validateIdentifier(it.text, "模块名称") ?: validateTargetDir() }
            }
            row("NC 模块编码：") {
                cell(ncModuleNameField)
                    .columns(COLUMNS_LARGE)
                    .align(AlignX.FILL)
                    .comment("用于生成 META-INF/module.xml 中的模块标识")
                    .validationOnInput { validateIdentifier(it.text, "NC 模块编码") }
                    .validationOnApply { validateIdentifier(it.text, "NC 模块编码") }
            }
            row("模块位置：") {
                val cellBuilder = cell(locationField)
                    .columns(COLUMNS_LARGE)
                    .align(AlignX.FILL)
                    .comment(buildPreviewText())
                    .validationOnApply {
                        if (it.text.isBlank()) ValidationInfo("请选择模块存放目录", it) else validateTargetDir()
                    }
                pathPreviewComment = cellBuilder.comment
            }
        }

        installSyncListeners()

        title = "新建 UAP 模块"
        isResizable = true
        init()
        okAction.putValue(Action.NAME, "创建")
        cancelAction.putValue(Action.NAME, "取消")
    }

    private fun installSyncListeners() {
        moduleNameField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                if (!ncNameManuallyEdited) {
                    syncingNcName = true
                    try {
                        ncModuleNameField.text = moduleNameField.text.trim()
                    } finally {
                        syncingNcName = false
                    }
                }
                updatePreview()
            }
        })
        ncModuleNameField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                if (!syncingNcName) {
                    ncNameManuallyEdited = ncModuleNameField.text.trim() != moduleNameField.text.trim()
                }
            }
        })
        locationField.textField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                updatePreview()
            }
        })
    }

    private fun updatePreview() {
        pathPreviewComment?.text = buildPreviewText()
    }

    private fun buildPreviewText(): String {
        val base = locationField.text.trim()
        val mod = moduleNameField.text.trim().ifEmpty { "<模块名称>" }
        return if (base.isEmpty()) "模块目录预览：$mod" else "将创建目录：${File(base, mod).path}"
    }

    private fun validateIdentifier(rawValue: String, label: String): ValidationInfo? {
        val value = rawValue.trim()
        if (value.isEmpty()) {
            return ValidationInfo("请输入$label")
        }
        if (!namePattern.matches(value) || value == "." || value == "..") {
            return ValidationInfo("${label}仅支持字母、数字、点、下划线或短横线")
        }
        return null
    }

    private fun validateTargetDir(): ValidationInfo? {
        val locationText = locationField.text.trim()
        val moduleNameText = moduleNameField.text.trim()
        if (locationText.isNotEmpty() && moduleNameText.isNotEmpty()) {
            val target = File(locationText, moduleNameText)
            if (target.exists()) {
                return ValidationInfo("目标目录已存在：${target.path}", moduleNameField)
            }
        }
        return null
    }

    override fun doOKAction() {
        val errors = centerPanel.validateAll()
        if (errors.isNotEmpty()) {
            return
        }
        val project = event.project ?: return
        val moduleNameText = moduleNameField.text.trim()
        val ncModuleNameText = ncModuleNameField.text.trim()
        val locationText = locationField.text.trim()
        val createdDirectory = File(locationText, moduleNameText)

        var createdModule: Module? = null
        try {
            val builder = UapModuleType().createModuleBuilder()
            val modulePath = createdDirectory.path
            builder.moduleFilePath = "$modulePath${File.separator}$moduleNameText.iml"
            builder.contentEntryPath = modulePath
            builder.name = moduleNameText
            createdModule = builder.commitModule(project, null)

            val util = ConfigureFileUtil()
            val metaInfDir = File(createdDirectory, "META-INF")
            metaInfDir.mkdirs()
            val moduleXml = File(metaInfDir, "module.xml")
            val template = util.readTemplate("module.xml")
            val content = MessageFormat.format(template, ncModuleNameText)
            util.outFile(moduleXml, content, "gb2312", false)
            LocalFileSystem.getInstance().refreshAndFindFileByIoFile(createdDirectory)

            ProjectManager.getInstance().setModuleLibrary(project, createdModule)
            UapNotifications.info(project, "UAP 模块已创建", "模块 $moduleNameText (编码: $ncModuleNameText) 创建完成")
            super.doOKAction()
        } catch (e: Exception) {
            val failedModule = createdModule
            if (failedModule != null && !failedModule.isDisposed) {
                try {
                    ApplicationManager.getApplication().runWriteAction {
                        val model = ModuleManager.getInstance(project).getModifiableModel()
                        model.disposeModule(failedModule)
                        model.commit()
                    }
                } catch (_: Exception) {
                }
            }
            FileUtil.delete(createdDirectory)
            UapNotifications.error(project, "创建 UAP 模块失败", e.message ?: e.javaClass.simpleName)
        }
    }

    override fun getPreferredFocusedComponent(): JComponent = moduleNameField

    override fun getDimensionServiceKey(): String = "uap.new.module.dialog.v3"

    override fun createCenterPanel(): JComponent = centerPanel
}
