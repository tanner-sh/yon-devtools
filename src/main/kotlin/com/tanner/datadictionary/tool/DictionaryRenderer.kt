package com.tanner.datadictionary.tool

import com.intellij.openapi.progress.ProgressIndicator
import com.tanner.datadictionary.entity.AggTable
import com.tanner.datadictionary.entity.ColumnInfo

class DictionaryRenderer @JvmOverloads constructor(
    tables: List<AggTable>,
    private val indicator: ProgressIndicator? = null
) {
    private class Field(val title: String, val width: Int, val value: (ColumnInfo) -> String)

    private val fields = listOf(
        Field("序号", 5) { it.columnId.toString() },
        Field("列名", 20) { it.columnName },
        Field("类型", 14) { it.type },
        Field("可空", 6) { it.nullAble },
        Field("默认值", 17) { it.defaultValue },
        Field("注释", 18) { it.comment },
        Field("枚举", 20) { it.enumValue.orEmpty() }
    )

    private class Section(val number: Int, table: AggTable) {
        val anchor = "tbl-$number"
        val name = table.tableInfo?.tableName.orEmpty()
        val comment = table.tableInfo?.comment.orEmpty()
        val title = if (comment.isBlank()) name else "$name ($comment)"
        val rows = table.columnInfoList.orEmpty().sortedBy { it.columnId }
    }

    private val sections = tables.mapIndexed { index, table -> Section(index + 1, table) }
    private val showDirectory = sections.size > 1

    fun renderHtml(out: Appendable): Unit = with(out) {
        val buffer = StringBuilder(8192)
        appendLine(
            """
            <!doctype html>
            <html lang="zh-CN">
            <head>
              <meta charset="UTF-8">
              <title>数据字典</title>
              <style>
                @page { size: A4 landscape; margin: 11mm 13mm; }
                body {
                  margin: 0;
                  color: #172f48;
                  font: 11px/1.35 -apple-system, "PingFang SC", "Microsoft YaHei", "Noto Sans CJK SC", sans-serif;
                  -webkit-print-color-adjust: exact;
                  print-color-adjust: exact;
                }
                @media screen { body { margin: 24px auto; padding: 0 24px; max-width: 1440px; } }
                nav { break-after: page; }
                ol { columns: 2; column-gap: 32px; }
                li { padding: 3px; break-inside: avoid; }
                a { color: #0969da; text-decoration: none; }
                section { margin-bottom: 22px; }
                h1, h2 { padding-bottom: 6px; border-bottom: 2px solid #3477ac; break-after: avoid; }
                h2 { font-size: 16px; margin: 0 0 10px; }
                span { color: #456787; font-weight: normal; margin-left: 12px; }
                table { width: 100%; border-collapse: collapse; table-layout: fixed; }
                thead { display: table-header-group; }
                tr { break-inside: avoid; }
                th, td { border: 1px solid #c8d7e4; padding: 2px 6px; text-align: left; }
                td { white-space: pre-wrap; }
                td, h2, li { overflow-wrap: anywhere; }
                th { background: #204c71; color: white; padding-block: 5px; }
                tr:nth-child(even) td { background: #f2f7fb; }
                tr > :first-child, tr > :nth-child(4) { text-align: center; }
                td:nth-child(2), td:nth-child(3), td:nth-child(5) {
                  font: 10.5px/1.4 Menlo, Consolas, monospace;
                }
              </style>
            </head>
            <body>
            """.trimIndent()
        )
        if (showDirectory) {
            appendLine("<nav><h1>数据字典目录</h1><ol>")
            for (section in sections) {
                appendLine("""<li><a href="#${section.anchor}">${escape(section.title)}</a></li>""")
            }
            appendLine("</ol></nav>")
        }
        for (section in sections) {
            indicator?.checkCanceled()
            appendLine("""<section id="${section.anchor}">""")
            append("<h2>")
            if (showDirectory) append("${section.number}. ")
            appendLine("${escape(section.name)}<span>${escape(section.comment)}</span></h2>")
            appendLine("<table><colgroup>")
            for (field in fields) append("""<col style="width:${field.width}%">""")
            append("</colgroup><thead><tr>")
            for (field in fields) append("<th>${field.title}</th>")
            appendLine("</tr></thead><tbody>")
            writeRows(section, buffer, markdown = false)
            appendLine("</tbody></table></section>")
        }
        appendLine("</body></html>")
    }

    fun renderMarkdown(out: Appendable): Unit = with(out) {
        val buffer = StringBuilder(8192)
        if (showDirectory) {
            appendLine("# 数据字典目录")
            appendLine()
            for (section in sections) {
                appendLine("${section.number}. [${markdown(section.title)}](#${section.anchor})")
            }
            appendLine()
        }
        for (section in sections) {
            indicator?.checkCanceled()
            if (showDirectory) appendLine("""<a id="${section.anchor}"></a>""")
            append("## ")
            if (showDirectory) append("${section.number}. ")
            appendLine(markdown(section.title))
            appendLine()
            appendLine(fields.joinToString("|", "|", "|") { it.title })
            appendLine(fields.joinToString("|", "|", "|") { ":------:" })
            writeRows(section, buffer, markdown = true)
            appendLine()
        }
    }

    // Flush bounded chunks instead of allocating a document or calling the writer for every cell.
    private fun Appendable.writeRows(section: Section, buffer: StringBuilder, markdown: Boolean) {
        buffer.setLength(0)
        for (row in section.rows) {
            buffer.append(if (markdown) "|" else "<tr>")
            for (field in fields) {
                if (!markdown) buffer.append("<td>")
                buffer.appendEscaped(field.value(row), markdown)
                buffer.append(if (markdown) "|" else "</td>")
            }
            if (!markdown) buffer.append("</tr>")
            buffer.appendLine()
            if (buffer.length >= 8192) {
                indicator?.checkCanceled()
                append(buffer)
                buffer.setLength(0)
            }
        }
        append(buffer)
        indicator?.checkCanceled()
    }

    private fun markdown(value: String) = buildString { appendEscaped(value, true) }

    private fun escape(value: String) = buildString { appendEscaped(value, false) }

    private fun StringBuilder.appendEscaped(value: String, markdown: Boolean) {
        var start = 0
        for (i in value.indices) {
            val replacement = when (val ch = value[i]) {
                '&' -> "&amp;"
                '<' -> "&lt;"
                '>' -> "&gt;"
                '"' -> "&quot;"
                '\'' -> "&#39;"
                '\\', '|', '[', ']' -> if (markdown) "\\$ch" else continue
                '\r' -> if (markdown) "<br>" else continue
                '\n' -> if (!markdown) continue else if (i > 0 && value[i - 1] == '\r') "" else "<br>"
                else -> continue
            }
            append(value, start, i).append(replacement)
            start = i + 1
        }
        append(value, start, value.length)
    }
}
