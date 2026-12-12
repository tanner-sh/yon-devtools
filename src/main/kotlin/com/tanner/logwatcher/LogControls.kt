package com.tanner.logwatcher

import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.Disposable
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.WrapLayout
import javax.swing.JPanel
import com.tanner.ui.UiPrefs
import com.tanner.ui.UapNotifications
import java.awt.datatransfer.StringSelection
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import javax.swing.JButton
import javax.swing.Timer
import javax.swing.event.DocumentEvent

/** A bounded replay buffer independent of the pending tail queue. Runs only on the EDT. */
internal class LogHistory {
    private data class Line(val source: String, val level: String, val raw: String, val frame: Boolean)
    private val lines = ArrayDeque<Line>()
    private val levels = mutableMapOf<String, String>()
    private val levelPattern = Regex("""\b(ERROR|WARN|INFO|DEBUG|TRACE|FATAL)\b""")
    private var chars = 0
    var level = "全部"
    var keyword = ""
    var source = ""
    var fold = false

    fun clear() {
        lines.clear()
        levels.clear()
        chars = 0
    }

    fun append(text: String): String = buildString {
        for (raw in text.lineSequence()) {
            if (raw.isEmpty()) continue
            val end = if (raw.startsWith('[')) raw.indexOf("] ") else -1
            val file = if (end > 0) raw.substring(1, end) else ""
            val message = if (end > 0) raw.substring(end + 2).trimStart() else raw.trimStart()
            val frame = message.startsWith("at ") || message.startsWith("... ")
            val continuation = frame || message.startsWith("Caused by:") || message.startsWith("Suppressed:")
            val severity = if (continuation) levels[file] ?: "ERROR"
                else levelPattern.find(message)?.value ?: if (message.contains("Exception") || message.contains("Error:")) "ERROR" else ""
            if (levels.size > 512) levels.clear()
            levels[file] = severity
            val line = Line(file, severity, raw, frame)
            lines.addLast(line)
            chars += raw.length
            while (lines.size > 5000 || chars > 2 * 1024 * 1024) chars -= lines.removeFirst().raw.length
            if (visible(line)) appendLine(raw)
        }
    }

    private fun visible(line: Line) = line.raw.startsWith("────") ||
        ((level == "全部" || level == line.level || (level == "ERROR" && line.level == "FATAL")) &&
            line.source.contains(source, true) && line.raw.contains(keyword, true) && !(fold && line.frame))

    fun replay() = buildString { for (line in lines) if (visible(line)) appendLine(line.raw) }

    fun latestException(): String {
        val last = lines.indexOfLast {
            it.source.contains(source, true) && (it.frame || it.raw.contains("Exception") || it.raw.contains("Error:"))
        }
        if (last < 0) return ""
        val file = lines[last].source
        val trace = ArrayList<String>()
        for (i in last downTo 0) {
            val line = lines[i]
            if (line.source != file) continue
            trace.add(line.raw)
            if (!line.frame && !line.raw.contains("Caused by:") && !line.raw.contains("Suppressed:")) break
        }
        return trace.asReversed().joinToString("\n")
    }
}

internal class LogControls(
    private val project: Project, private val console: ConsoleView
) : Disposable {
    private val prefs = UiPrefs(project, "logs")
    private val history = LogHistory()
    private val level = ComboBox(arrayOf("全部", "ERROR", "WARN", "INFO", "DEBUG", "TRACE"))
    private val keyword = JBTextField(prefs["keyword"], 12)
    private val source = JBTextField(prefs["source"], 10)
    private val fold = JBCheckBox("折叠堆栈", prefs.flag("fold"))
    private val follow = JBCheckBox("自动滚动", prefs.flag("follow", true))
    private val timer = Timer(150) { updateFilters() }.apply { isRepeats = false }
    val panel = JPanel(WrapLayout(java.awt.FlowLayout.LEFT))

    init {
        level.selectedItem = prefs["level"].ifEmpty { "全部" }
        keyword.emptyText.text = "日志关键字"
        source.emptyText.text = "来源文件名"
        panel.add(level)
        panel.add(keyword)
        panel.add(source)
        panel.add(fold)
        panel.add(follow)
        panel.add(JButton("复制异常").apply {
            toolTipText = "复制当前来源最近一条异常的完整堆栈"
            addActionListener {
                val trace = history.latestException()
                if (trace.isEmpty()) UapNotifications.info(project, "没有可复制的异常", "请检查当前日志来源")
                else CopyPasteManager.getInstance().setContents(StringSelection(trace))
            }
        })
        panel.add(JButton("时间标记").apply {
            addActionListener { print("──── ${LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss.SSS"))} ────\n") }
        })
        val changes = object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = timer.restart()
        }
        keyword.document.addDocumentListener(changes)
        source.document.addDocumentListener(changes)
        level.addActionListener { updateFilters() }
        fold.addActionListener { updateFilters() }
        follow.addActionListener {
            prefs["follow"] = follow.isSelected
            if (follow.isSelected) console.requestScrollingToEnd()
        }
        updateFilters()
    }

    private fun updateFilters() {
        history.level = level.selectedItem.toString()
        history.keyword = keyword.text.trim()
        history.source = source.text.trim()
        history.fold = fold.isSelected
        prefs["level"] = history.level
        prefs["keyword"] = history.keyword
        prefs["source"] = history.source
        prefs["fold"] = history.fold
        console.clear()
        show(history.replay())
    }

    fun clear() {
        history.clear()
        console.clear()
    }

    fun print(text: String) = show(history.append(text))

    private fun show(text: String) {
        if (text.isEmpty()) return
        val editor = (console as? ConsoleViewImpl)?.editor
        val scroll = editor?.scrollingModel?.verticalScrollOffset
        console.print(text, ConsoleViewContentType.NORMAL_OUTPUT)
        if (follow.isSelected) console.requestScrollingToEnd()
        else if (editor != null && scroll != null) console.performWhenNoDeferredOutput {
            if (!editor.isDisposed && !follow.isSelected) editor.scrollingModel.scrollVertically(scroll)
        }
    }

    override fun dispose() {
        timer.stop()
        history.clear()
    }
}
