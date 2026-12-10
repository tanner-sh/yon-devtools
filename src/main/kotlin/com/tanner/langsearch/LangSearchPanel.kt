package com.tanner.langsearch

import com.intellij.icons.AllIcons
import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.Disposable
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.JBPopupMenu
import com.intellij.openapi.ui.MessageType
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.JarFileSystem
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.PopupHandler
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.tanner.base.UapProjectEnvironment
import com.tanner.ui.BulkTableModel
import com.tanner.ui.TableUiSupport
import com.tanner.ui.UapNotifications
import java.awt.BorderLayout
import java.awt.Component
import java.awt.datatransfer.StringSelection
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPanel

class LangSearchPanel(
    private val project: Project?,
    parentDisposable: Disposable? = null
) : SimpleToolWindowPanel(true, true), Disposable {

    val searchField = SearchTextField(true)
    val searchBtn = JButton("搜索", AllIcons.Actions.Find)
    val statusLabel = JBLabel("输入多语键或文本后按回车开始检索").apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.smallFont()
        border = JBUI.Borders.empty(4, 8)
    }

    val resultTable = JBTable(
        BulkTableModel(
            arrayOf("序号", "行号", "语言", "内容 (Key=Value)", "文件位置", "内部路径"),
            arrayOf(
                Int::class.javaObjectType,
                Int::class.javaObjectType,
                String::class.java,
                String::class.java,
                String::class.java,
                String::class.java
            ),
            emptySet()
        )
    )

    @Volatile
    private var disposed = false

    init {
        if (parentDisposable != null) {
            com.intellij.openapi.util.Disposer.register(parentDisposable, this)
        }

        searchField.textEditor.emptyText.text = "搜索 NC Home/langlib 语言包中的编码或显示文本"

        TableUiSupport.configureNativeTable(
            resultTable,
            "暂无检索结果（双击结果行可直接在编辑器内打开并跳转到对应行）",
            52, 56, 84, 340, 280, 220
        )

        val rowActionsToolbar = TableUiSupport.createInlineActionToolbar(
            resultTable,
            TableUiSupport.simpleAction(
                "在编辑器中打开",
                "在 IDE 编辑器中打开语言文件并定位到行",
                AllIcons.Actions.EditSource,
                { resultTable.selectedRow >= 0 }
            ) { openSelectedInEditor() },
            TableUiSupport.simpleAction(
                "复制多语键 (Key)",
                "复制选中行的多语资源键",
                AllIcons.Actions.Copy,
                { resultTable.selectedRow >= 0 }
            ) { copySelectedPart(copyKey = true) },
            TableUiSupport.simpleAction(
                "复制多语值 (Value)",
                "复制选中行的多语翻译文本",
                AllIcons.Actions.PrettyPrint,
                { resultTable.selectedRow >= 0 }
            ) { copySelectedPart(copyKey = false) },
            TableUiSupport.simpleAction(
                "定位来源 JAR",
                "在系统文件管理器中显示语言包 JAR 文件",
                AllIcons.Actions.MenuOpen,
                { resultTable.selectedRow >= 0 }
            ) { revealSelectedJar() }
        )

        val topHeader = panel {
            row {
                cell(searchField).align(AlignX.FILL).resizableColumn()
                cell(searchBtn)
                cell(rowActionsToolbar)
            }
        }.apply {
            border = JBUI.Borders.empty(6, 8, 4, 8)
        }

        val body = JPanel(BorderLayout()).apply {
            add(topHeader, BorderLayout.NORTH)
            add(JBScrollPane(resultTable), BorderLayout.CENTER)
            add(statusLabel, BorderLayout.SOUTH)
        }
        setContent(body)

        installListeners()
    }

    private fun installListeners() {
        searchBtn.addActionListener { triggerSearch() }
        searchField.textEditor.addActionListener { triggerSearch() }

        resultTable.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) {
                    openSelectedInEditor()
                }
            }
        })

        resultTable.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER && resultTable.selectedRow >= 0) {
                    e.consume()
                    openSelectedInEditor()
                }
            }
        })

        resultTable.addMouseListener(object : PopupHandler() {
            override fun invokePopup(comp: Component, x: Int, y: Int) {
                val rowAtPoint = resultTable.rowAtPoint(java.awt.Point(x, y))
                if (rowAtPoint >= 0 && !resultTable.isRowSelected(rowAtPoint)) {
                    resultTable.setRowSelectionInterval(rowAtPoint, rowAtPoint)
                }
                if (resultTable.selectedRow < 0) {
                    return
                }
                val menu = JBPopupMenu()
                menu.add(JMenuItem("在编辑器中打开并定位行", AllIcons.Actions.EditSource).apply {
                    addActionListener { openSelectedInEditor() }
                })
                menu.add(JMenuItem("复制多语键 (Key)", AllIcons.Actions.Copy).apply {
                    addActionListener { copySelectedPart(copyKey = true) }
                })
                menu.add(JMenuItem("复制多语文本 (Value)", AllIcons.Actions.PrettyPrint).apply {
                    addActionListener { copySelectedPart(copyKey = false) }
                })
                menu.addSeparator()
                menu.add(JMenuItem(RevealFileAction.getActionName(), AllIcons.Actions.MenuOpen).apply {
                    addActionListener { revealSelectedJar() }
                })
                menu.show(comp, x, y)
            }
        })
    }

    fun focusSearchInput() {
        searchField.textEditor.requestFocusInWindow()
        searchField.textEditor.selectAll()
    }

    fun triggerSearch() {
        val keyword = searchField.text.trim()
        if (keyword.isEmpty()) {
            UapNotifications.showInlineBalloon(searchField, "请输入需要搜索的多语键或文本", MessageType.INFO)
            return
        }
        if (!searchBtn.isEnabled) {
            return
        }
        val homePath = UapProjectEnvironment.getInstance(project)?.uapHomePath.orEmpty().trim()
        if (homePath.isEmpty() || !File(homePath).isDirectory) {
            UapNotifications.notifyMissingNcHome(project, "请先配置有效的 NC Home 目录后再检索多语包")
            return
        }
        val langDir = File(homePath, "langlib")
        if (!langDir.isDirectory) {
            UapNotifications.warn(project, "未找到多语目录", "当前 NC Home 下不存在 langlib 目录：${langDir.path}")
            return
        }

        searchField.addCurrentTextToHistory()
        (resultTable.model as BulkTableModel).clearRows()
        searchBtn.isEnabled = false
        searchField.isEnabled = false
        statusLabel.text = "正在扫描 $homePath/langlib 下的语言包…"
        resultTable.setPaintBusy(true)

        val task = object : Task.Backgroundable(project, "正在检索 UAP 多语资源包…", true) {
            private var results: List<LangInfo> = emptyList()
            private val warnings = ArrayList<String>()
            private var failure: Exception? = null

            private fun isUnavailable(): Boolean =
                disposed || (project != null && project.isDisposed)

            private fun restoreUi() {
                if (isUnavailable()) return
                searchBtn.isEnabled = true
                searchField.isEnabled = true
                resultTable.setPaintBusy(false)
            }

            override fun run(indicator: ProgressIndicator) {
                try {
                    indicator.isIndeterminate = true
                    results = SearchAction.scanLanguageJars(homePath, keyword, indicator, warnings)
                } catch (canceled: ProcessCanceledException) {
                    throw canceled
                } catch (e: Exception) {
                    failure = e
                }
            }

            override fun onSuccess() {
                if (isUnavailable()) return
                restoreUi()
                val err = failure
                if (err != null) {
                    statusLabel.text = "检索失败"
                    UapNotifications.error(project, "多语检索失败", err.message ?: err.javaClass.simpleName)
                    return
                }
                val rows = results.mapIndexed { idx, info ->
                    arrayOf<Any?>(
                        idx + 1,
                        info.lineNumber,
                        info.language,
                        info.text,
                        info.path,
                        info.internalPath
                    )
                }
                (resultTable.model as BulkTableModel).replaceRows(rows)
                statusLabel.text = "共找到 ${results.size} 条匹配项（双击可在编辑器打开定位行）"
                if (warnings.isNotEmpty()) {
                    UapNotifications.warn(
                        project,
                        "部分语言包读取跳过",
                        "有 ${warnings.size} 个 JAR 读取异常，详见 IDE 日志"
                    )
                }
            }

            override fun onCancel() {
                if (isUnavailable()) return
                restoreUi()
                statusLabel.text = "已取消多语检索"
            }

            override fun onThrowable(error: Throwable) {
                if (isUnavailable()) return
                restoreUi()
                statusLabel.text = "检索失败"
                UapNotifications.error(project, "多语检索异常", error.message ?: error.javaClass.simpleName)
            }
        }
        ProgressManager.getInstance().run(task)
    }

    private fun selectedRowData(): SelectedLangRow? {
        val viewRow = resultTable.selectedRow
        if (viewRow < 0) return null
        val modelRow = resultTable.convertRowIndexToModel(viewRow)
        val model = resultTable.model
        val lineNumber = (model.getValueAt(modelRow, 1) as? Number)?.toInt() ?: 1
        val content = model.getValueAt(modelRow, 3)?.toString().orEmpty()
        val jarPath = model.getValueAt(modelRow, 4)?.toString().orEmpty()
        val internalPath = model.getValueAt(modelRow, 5)?.toString().orEmpty()
        return SelectedLangRow(lineNumber, content, jarPath, internalPath)
    }

    private fun openSelectedInEditor() {
        val row = selectedRowData() ?: return
        val file = File(row.jarPath)
        if (!file.exists()) {
            UapNotifications.warn(project, "文件不存在", row.jarPath)
            return
        }
        val activeProject = project
        if (activeProject != null && !activeProject.isDisposed) {
            val normalizedJarPath = FileUtil.toSystemIndependentName(file.absolutePath)
            val entryPath = row.internalPath.trimStart('/')
            val virtualFile = if (file.name.endsWith(".jar", ignoreCase = true) && entryPath.isNotEmpty()) {
                JarFileSystem.getInstance().findFileByPath(normalizedJarPath + JarFileSystem.JAR_SEPARATOR + entryPath)
            } else {
                LocalFileSystem.getInstance().findFileByIoFile(file)
            }
            if (virtualFile != null) {
                OpenFileDescriptor(activeProject, virtualFile, (row.lineNumber - 1).coerceAtLeast(0), 0)
                    .navigate(true)
                return
            }
        }
        RevealFileAction.openFile(file)
    }

    private fun copySelectedPart(copyKey: Boolean) {
        val row = selectedRowData() ?: return
        val eqIdx = row.content.indexOf('=')
        val textToCopy = when {
            eqIdx < 0 -> row.content.trim()
            copyKey -> row.content.substring(0, eqIdx).trim()
            else -> row.content.substring(eqIdx + 1).trim()
        }
        CopyPasteManager.getInstance().setContents(StringSelection(textToCopy))
        val anchor: JComponent = resultTable
        UapNotifications.showInlineBalloon(
            anchor,
            "已复制${if (copyKey) "多语键" else "多语文本"}：$textToCopy",
            MessageType.INFO
        )
    }

    private fun revealSelectedJar() {
        val row = selectedRowData() ?: return
        val file = File(row.jarPath)
        if (!file.exists()) {
            UapNotifications.warn(project, "文件不存在", row.jarPath)
            return
        }
        RevealFileAction.openFile(file)
    }

    override fun dispose() {
        disposed = true
    }

    private data class SelectedLangRow(
        val lineNumber: Int,
        val content: String,
        val jarPath: String,
        val internalPath: String
    )
}
