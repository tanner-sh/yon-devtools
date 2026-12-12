package com.tanner.patcher.action

import com.tanner.ui.UiPrefs
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.CompilerModuleExtension
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.Computable
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileVisitor
import com.intellij.task.ProjectTaskManager
import com.intellij.ui.ListSpeedSearch
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.RowLayout
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.tanner.base.UapProjectEnvironment
import com.tanner.base.YonDevToolsPaths
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications
import com.tanner.ui.UapUiComponents
import com.tanner.ui.VirtualFileListCellRenderer
import java.awt.BorderLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import javax.swing.Action
import javax.swing.DefaultListModel
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.event.ListDataEvent
import javax.swing.event.ListDataListener

class PatcherDialog(private val event: AnActionEvent) : DialogWrapper(event.project) {

    companion object {
        private val IGNORED_COMPILE_DIR_NAMES = setOf("target", "out", "build")

        @JvmStatic
        @JvmOverloads
        fun collectJavaFilesToCompile(
            selectedFiles: Array<VirtualFile>,
            project: Project? = null
        ): List<VirtualFile> {
            val activeProject = project?.takeIf { !it.isDisposed }
            return if (activeProject != null) {
                ApplicationManager.getApplication().runReadAction(Computable {
                    collectJavaFilesInternal(selectedFiles, activeProject)
                })
            } else {
                collectJavaFilesInternal(selectedFiles, null)
            }
        }

        private fun collectJavaFilesInternal(
            selectedFiles: Array<VirtualFile>,
            project: Project?
        ): List<VirtualFile> {
            val result = LinkedHashSet<VirtualFile>()
            val fileIndex = project?.takeIf { !it.isDisposed }?.let {
                com.intellij.openapi.roots.ProjectFileIndex.getInstance(it)
            }
            val prodSourceRoots = ArrayList<Path>()
            val testSourceRoots = ArrayList<Path>()
            val contentRoots = ArrayList<Path>()
            val outputDirs = HashSet<Path>()
            if (project != null && !project.isDisposed) {
                for (mod in ModuleManager.getInstance(project).modules) {
                    val rootMgr = com.intellij.openapi.roots.ModuleRootManager.getInstance(mod)
                    rootMgr.contentRoots.forEach { contentRoots.add(Path.of(it.path).toAbsolutePath().normalize()) }
                    val prod = rootMgr.getSourceRoots(false).map { Path.of(it.path).toAbsolutePath().normalize() }
                    val prodSet = prod.toSet()
                    prodSourceRoots.addAll(prod)
                    rootMgr.getSourceRoots(true)
                        .map { Path.of(it.path).toAbsolutePath().normalize() }
                        .filter { it !in prodSet }
                        .forEach { testSourceRoots.add(it) }
                    val ext = CompilerModuleExtension.getInstance(mod)
                    ext?.compilerOutputPath?.path?.let { outputDirs.add(Path.of(it).toAbsolutePath().normalize()) }
                    ext?.compilerOutputPathForTests?.path?.let { outputDirs.add(Path.of(it).toAbsolutePath().normalize()) }
                }
            }

            for (root in selectedFiles) {
                if (!root.isValid) continue
                VfsUtilCore.visitChildrenRecursively(root, object : VirtualFileVisitor<Void>() {
                    override fun visitFile(file: VirtualFile): Boolean {
                        if (file.isDirectory) {
                            val dirPath = Path.of(file.path).toAbsolutePath().normalize()
                            if (dirPath in outputDirs) {
                                return false
                            }
                            if (fileIndex != null && fileIndex.isInTestSourceContent(file)) {
                                return false
                            }
                            val skip = ExportPatcherUtil.shouldSkipDirectoryInPatchScan(
                                dir = dirPath,
                                prodSourceRoots = prodSourceRoots,
                                testSourceRoots = testSourceRoots,
                                contentRoots = contentRoots
                            )
                            return !skip
                        }
                        if (!file.name.endsWith(".java")) {
                            return true
                        }
                        val normPath = file.path.replace('\\', '/')
                        val isTestFile = (fileIndex != null && fileIndex.isInTestSourceContent(file)) ||
                            (project != null && !project.isDisposed && com.intellij.openapi.roots.TestSourcesFilter.isTestSources(file, project)) ||
                            normPath.contains("/src/test/") || normPath.contains("/test/java/")
                        if (isTestFile) {
                            return true
                        }
                        val isProdSource = (fileIndex != null && fileIndex.isInSourceContent(file)) ||
                            normPath.contains("/src/")
                        if (isProdSource) {
                            result.add(file)
                        }
                        return true
                    }
                })
            }
            return result.toList()
        }
    }

    @Volatile
    private var dialogDisposed = false
    private val savePathField: TextFieldWithBrowseButton = UapUiComponents.createDirectoryBrowseField(
        project = event.project,
        chooserTitle = "选择补丁输出目录"
    )
    private val patcherNameField = JBTextField()
    private val projectNameField = JBTextField()
    private val developerField = JBTextField()
    private val uapVersionField = JBTextField()
    private val serverNameField = JBTextField("nccloud")

    private val compression = com.intellij.openapi.ui.ComboBox(arrayOf("标准", "快速", "最小体积"))
    private val naming = com.intellij.openapi.ui.ComboBox(arrayOf("版本 + 日期 + 开发者 + 补丁名", "仅补丁名"))
    private val autoCompileCheckBox = JBCheckBox("导出前自动增量编译", true)
    private val srcFlagCheckBox = JBCheckBox("包含 Java 源文件", true)
    private val cloudFlagCheckBox = JBCheckBox("Cloud 前端补丁模式")
    private val needDeployCheckBox = JBCheckBox("生成中间件部署信息")
    private val needClearSwingCache = JBCheckBox("清理 Swing 客户端缓存")
    private val needClearBrowserCache = JBCheckBox("清理浏览器缓存")

    private val functionDescription = JBTextArea(3, 24).apply {
        lineWrap = true
        wrapStyleWord = true
        emptyText.text = "简要描述本次补丁修复的问题或新增功能（选填）"
    }
    private val configDescription = JBTextArea(3, 24).apply {
        lineWrap = true
        wrapStyleWord = true
        text = "不需要配置"
    }

    private val fileListModel = DefaultListModel<VirtualFile>()
    private val fieldList = JBList(fileListModel)
    private val fileCountLabel = JBLabel().apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.smallFont()
    }
    private lateinit var decoratedFilePanel: JPanel
    private val centerPanel: DialogPanel

    init {
        val selectedFiles = event.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)
        selectedFiles?.forEach { fileListModel.addElement(it) }

        loadDefaults()
        configureFileList()

        patcherNameField.emptyText.text = "补丁包名称（必填）"
        projectNameField.emptyText.text = "项目或客户名称（选填）"
        developerField.emptyText.text = "开发者姓名"
        uapVersionField.emptyText.text = "例如 ncc2105 / nc65"

        val descriptionSplitter = OnePixelSplitter(false, 0.5f).apply {
            firstComponent = createTextAreaCard("功能说明", functionDescription)
            secondComponent = createTextAreaCard("环境配置说明", configDescription)
            preferredSize = JBUI.size(0, 110)
        }

        centerPanel = panel {
            group("基本信息") {
                row("保存目录：") {
                    cell(savePathField)
                        .align(AlignX.FILL)
                        .validationOnApply {
                            if (it.text.isBlank()) ValidationInfo("请选择补丁保存目录", it) else null
                        }
                }
                row("补丁名称：") {
                    cell(patcherNameField)
                        .align(AlignX.FILL)
                        .resizableColumn()
                        .focused()
                        .validationOnInput {
                            if (it.text.isBlank()) ValidationInfo("请输入补丁名称", it) else null
                        }
                        .validationOnApply {
                            if (it.text.isBlank()) ValidationInfo("请输入补丁名称", it) else null
                        }
                    label("项目名称：")
                    cell(projectNameField).align(AlignX.FILL).resizableColumn()
                }.layout(RowLayout.PARENT_GRID)
                row("开发者：") {
                    cell(developerField)
                        .align(AlignX.FILL)
                        .resizableColumn()
                        .validationOnApply {
                            if (it.text.isBlank()) ValidationInfo("请输入开发者名称", it) else null
                        }
                    label("UAP 版本：")
                    cell(uapVersionField)
                        .align(AlignX.FILL)
                        .resizableColumn()
                        .validationOnApply {
                            if (it.text.isBlank()) ValidationInfo("请输入 UAP 版本", it) else null
                        }
                }.layout(RowLayout.PARENT_GRID)
            }

            group("导出选项") {
                row("ZIP 压缩：") {
                    cell(compression)
                    label("命名规则：")
                    cell(naming)
                }
                row {
                    cell(autoCompileCheckBox)
                    cell(srcFlagCheckBox)
                    cell(needDeployCheckBox)
                    cell(needClearSwingCache)
                    cell(needClearBrowserCache)
                }
                row {
                    cell(cloudFlagCheckBox)
                    label("Web 服务目录名：")
                    cell(serverNameField).align(AlignX.FILL).resizableColumn()
                }
            }

            collapsibleGroup("补丁说明") {
                row {
                    cell(descriptionSplitter).align(AlignX.FILL)
                }
            }.apply {
                expanded = true
            }

            group("导出文件清单") {
                row {
                    cell(decoratedFilePanel)
                        .align(Align.FILL)
                        .resizableColumn()
                        .validationOnApply {
                            if (fileListModel.isEmpty) ValidationInfo("请至少保留或添加一个要导出的文件", fieldList) else null
                        }
                }.resizableRow()
                row {
                    cell(fileCountLabel)
                }
            }
        }.apply {
            preferredSize = JBUI.size(880, 620)
        }

        updateFileCountLabel()
        title = "导出 UAP 补丁"
        isResizable = true
        init()
        okAction.putValue(Action.NAME, "导出补丁")
        cancelAction.putValue(Action.NAME, "取消")
    }

    private fun configureFileList() {
        fieldList.setEmptyText("当前未选择导出文件，点击上方 + 按钮添加文件或目录")
        fieldList.cellRenderer = VirtualFileListCellRenderer(event.project)
        ListSpeedSearch.installOn(fieldList) { it.name }

        fieldList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) {
                    val project = event.project ?: return
                    val selected = fieldList.selectedValue ?: return
                    if (!selected.isDirectory && selected.isValid) {
                        OpenFileDescriptor(project, selected).navigate(true)
                    }
                }
            }
        })

        fileListModel.addListDataListener(object : ListDataListener {
            override fun intervalAdded(e: ListDataEvent) = updateFileCountLabel()
            override fun intervalRemoved(e: ListDataEvent) = updateFileCountLabel()
            override fun contentsChanged(e: ListDataEvent) = updateFileCountLabel()
        })

        decoratedFilePanel = ToolbarDecorator.createDecorator(fieldList)
            .disableUpDownActions()
            .setAddAction { addMoreFiles() }
            .setRemoveAction { removeSelectedFiles() }
            .createPanel()
    }

    private fun addMoreFiles() {
        val project = event.project
        val descriptor = FileChooserDescriptor(true, true, false, false, false, true)
            .withTitle("添加要打入补丁的文件或目录")
        val baseDir = project?.basePath?.let { LocalFileSystem.getInstance().findFileByIoFile(File(it)) }
        val chosen = FileChooser.chooseFiles(descriptor, project, baseDir)
        val existingPaths = (0 until fileListModel.size()).map { fileListModel.getElementAt(it).path }.toHashSet()
        for (vf in chosen) {
            if (existingPaths.add(vf.path)) {
                fileListModel.addElement(vf)
            }
        }
    }

    private fun removeSelectedFiles() {
        val selectedIndices = fieldList.selectedIndices
        for (i in selectedIndices.indices.reversed()) {
            fileListModel.remove(selectedIndices[i])
        }
    }

    private fun updateFileCountLabel() {
        val count = fileListModel.size()
        fileCountLabel.text = if (count == 0) {
            "尚未选择任何文件"
        } else {
            "共包含 $count 个文件/目录项（双击条目可在编辑器预览，输入文件名可快速定位）"
        }
    }

    private fun createTextAreaCard(title: String, area: JBTextArea): JPanel {
        return JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            border = JBUI.Borders.empty(0, 4)
            add(JBLabel("$title："), BorderLayout.NORTH)
            add(JBScrollPane(area), BorderLayout.CENTER)
        }
    }

    private fun loadDefaults() {
        val environment = UapProjectEnvironment.getInstance(event.project)
        val defaultDir = YonDevToolsPaths.resolveDefaultExportDir(
            environment?.lastPatcherPath,
            environment?.mostRecentExportPath()
        )
        var userName = environment?.developer
        val version = environment?.uapVersion.orEmpty()
        if (userName.isNullOrBlank()) {
            userName = System.getProperty("user.name", "developer")
        }
        savePathField.text = FileUtil.toSystemDependentName(defaultDir.toString())
        val prefs = UiPrefs(event.project, "patch")
        compression.selectedIndex = prefs["compression"].toIntOrNull()?.takeIf { it in 0..2 } ?: 0
        naming.selectedIndex = if (prefs.flag("short")) 1 else 0
        projectNameField.text = prefs["project"]
        patcherNameField.text = prefs["name"]
        srcFlagCheckBox.isSelected = prefs.flag("source", true)
        autoCompileCheckBox.isSelected = prefs.flag("compile", true)
        cloudFlagCheckBox.isSelected = prefs.flag("cloud")
        needDeployCheckBox.isSelected = prefs.flag("deploy")
        developerField.text = userName
        uapVersionField.text = version
        val configuredActiveWebApp = environment?.activeWebApp?.trim().orEmpty()
        if (configuredActiveWebApp.isNotEmpty()) {
            serverNameField.text = configuredActiveWebApp
        } else if (version == "fbip81") {
            serverNameField.text = "fbip"
        }
    }

    override fun doValidate(): ValidationInfo? {
        val errors = centerPanel.validateAll()
        return errors.firstOrNull()
    }

    override fun doOKAction() {
        if (doValidate() != null) {
            return
        }
        val project = event.project
        val exportPath = savePathField.text.trim()
        val patchName = patcherNameField.text.trim()
        val developerName = developerField.text.trim()
        val versionText = uapVersionField.text.trim()
        val selectedFiles = (0 until fileListModel.size())
            .mapNotNull { fileListModel.getElementAt(it)?.takeIf { vf -> vf.isValid } }
            .toTypedArray()

        if (selectedFiles.isEmpty()) {
            UapNotifications.warn(project, "没有有效的导出文件", "所选文件已失效，请重新添加")
            return
        }

        val util: ExportPatcherUtil
        val output: Path
        try {
            util = ExportPatcherUtil(
                project,
                selectedFiles,
                exportPath,
                patchName,
                srcFlagCheckBox.isSelected,
                serverNameField.text.trim(),
                cloudFlagCheckBox.isSelected,
                projectNameField.text.trim(),
                needDeployCheckBox.isSelected,
                needClearSwingCache.isSelected,
                needClearBrowserCache.isSelected,
                functionDescription.text,
                configDescription.text,
                developerName,
                versionText,
                compression = intArrayOf(-1, 1, 9)[compression.selectedIndex],
                shortName = naming.selectedIndex == 1
            )
            output = util.zipPath
        } catch (exception: Exception) {
            UapNotifications.error(project, "补丁参数校验失败", exception.message ?: "请检查导出配置")
            return
        }

        val replaceExisting = Files.exists(output, LinkOption.NOFOLLOW_LINKS)
        if (replaceExisting) {
            if (!Files.isRegularFile(output, LinkOption.NOFOLLOW_LINKS)) {
                UapNotifications.error(project, "导出路径冲突", "目标补丁路径不是普通文件：\n$output")
                return
            }
            val confirmed = MessageDialogBuilder.yesNo(
                "替换已有补丁",
                "目标位置已存在同名补丁包，是否覆盖？\n$output"
            ).yesText("覆盖导出").noText("取消").asWarning().ask(centerPanel)
            if (!confirmed) {
                return
            }
        }

        val environment = UapProjectEnvironment.getInstance(project)
        if (environment != null) {
            environment.lastPatcherPath = exportPath
            environment.developer = developerName
            environment.uapVersion = versionText
        }

        UiPrefs(project, "patch").apply {
            this["compression"] = compression.selectedIndex
            this["short"] = naming.selectedIndex == 1
            this["name"] = patchName
            this["project"] = projectNameField.text.trim()
            this["source"] = srcFlagCheckBox.isSelected
            this["compile"] = autoCompileCheckBox.isSelected
            this["cloud"] = cloudFlagCheckBox.isSelected
            this["deploy"] = needDeployCheckBox.isSelected
        }
        val shouldAutoCompile = autoCompileCheckBox.isSelected
        val javaFilesToCompile = if (shouldAutoCompile) collectJavaFilesToCompile(selectedFiles, project) else emptyList()

        // Must close the modal DialogWrapper BEFORE invoking ProjectTaskManager.compile or Task.Backgroundable!
        // IntelliJ's JPS compiler and Task.Backgroundable.onSuccess schedule execution in ModalityState.NON_MODAL,
        // which would otherwise deadlock while a modal dialog remains open on screen.
        close(OK_EXIT_CODE)

        if (shouldAutoCompile && javaFilesToCompile.isNotEmpty() && project != null && !project.isDisposed) {
            FileDocumentManager.getInstance().saveAllDocuments()
            ProjectTaskManager.getInstance(project)
                .compile(*javaFilesToCompile.toTypedArray())
                .onSuccess { result ->
                    if (project.isDisposed || result.isAborted) {
                        return@onSuccess
                    }
                    if (result.hasErrors()) {
                        UapNotifications.error(project, "增量编译未通过，已中止导出补丁", "请先在构建窗口修复编译错误后再导出补丁")
                        return@onSuccess
                    }
                    refreshCompilerOutputs(project)
                    runExportTask(project, util, output, replaceExisting)
                }
                .onError { err ->
                    if (!project.isDisposed) {
                        UapNotifications.error(
                            project,
                            "自动增量编译异常",
                            err.message ?: "自动编译未能完成，请手动编译模块后重试"
                        )
                    }
                }
        } else {
            runExportTask(project, util, output, replaceExisting)
        }
    }

    private fun refreshCompilerOutputs(project: Project) {
        if (project.isDisposed) return
        val outputDirs = ApplicationManager.getApplication().runReadAction(Computable {
            if (project.isDisposed) return@Computable emptyList()
            ModuleManager.getInstance(project).modules.mapNotNull { mod ->
                CompilerModuleExtension.getInstance(mod)?.compilerOutputPath
            }
        })
        if (outputDirs.isNotEmpty()) {
            VfsUtil.markDirtyAndRefresh(false, true, true, *outputDirs.toTypedArray())
        }
    }

    private fun runExportTask(
        project: Project?,
        util: ExportPatcherUtil,
        output: Path,
        replaceExisting: Boolean
    ) {
        UapBackgroundTasks.run(
            project = project,
            title = "正在打包导出 UAP 补丁…",
            cancellable = true,
            backgroundWork = { indicator ->
                val start = System.nanoTime()
                util.exportPatcher(indicator, replaceExisting)
                UapNotifications.exportStats(start, output.toFile().length())
            },
            onSuccess = {
                UapNotifications.notifyFileExported(
                    project,
                    "UAP 补丁导出成功",
                    "${util.zipName} · $it",
                    output.toFile()
                )
            },
            errorNotificationTitle = "导出 UAP 补丁失败"
        )
    }

    override fun dispose() {
        dialogDisposed = true
        super.dispose()
    }

    override fun getDimensionServiceKey(): String = "yon.devtools.uap.patcher.export.dialog"

    override fun getPreferredFocusedComponent(): JComponent = patcherNameField

    override fun createCenterPanel(): JComponent = centerPanel
}
