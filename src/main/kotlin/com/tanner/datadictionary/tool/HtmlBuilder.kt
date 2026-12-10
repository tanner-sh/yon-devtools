package com.tanner.datadictionary.tool

import com.tanner.datadictionary.entity.AggTable
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class HtmlBuilder : IExportBuilder {

    @Throws(Exception::class)
    override fun build(aggTableList: List<AggTable>, exportDirPath: String) {
        val filePath = Path.of(exportDirPath, "datadictionary.html").toString()
        val markdownContent = getMarkdownContent(aggTableList)
        Files.writeString(Path.of(filePath), markdownContent, StandardCharsets.UTF_8)
    }

    private fun getMarkdownContent(aggTableList: List<AggTable>): String {
        val htmlBuilder = StringBuilder()
        // 在 StringBuilder 中添加 HTML 标签和内容
        htmlBuilder.append("<!doctype html><html><head><meta charset=\"UTF-8\"></head><body>")
        // 添加标题
        htmlBuilder.append("<h1>数据字典</h1>")
        for (aggTable in aggTableList) {
            val index = aggTableList.indexOf(aggTable) + 1
            val tableInfo = checkNotNull(aggTable.tableInfo)
            val columnInfoList = checkNotNull(aggTable.columnInfoList)
            val oneTableContent = StringBuilder()
            //拼接二级标题
            oneTableContent.append("<h2>")
            oneTableContent.append(index).append(".").append(escapeHtml(tableInfo.tableName)).append(" ")
            oneTableContent.append(escapeHtml(tableInfo.comment)).append("</h2>")
            //拼接表格
            //表格头
            oneTableContent.append("<table border=\"1\" cellspacing=\"0\">")
            oneTableContent.append("<thead>")
            oneTableContent.append("<tr><th>序列</th><th>列名</th><th>类型</th><th>可空</th><th>默认值</th><th>注释</th><th>枚举</th></tr>")
            oneTableContent.append("</thead>")
            //表格体
            oneTableContent.append("<tbody>")
            for (columnInfo in columnInfoList) {
                oneTableContent.append("<tr>")
                oneTableContent.append("<td>").append(columnInfo.columnId).append("</td>")
                oneTableContent.append("<td>").append(escapeHtml(columnInfo.columnName)).append("</td>")
                oneTableContent.append("<td>").append(escapeHtml(columnInfo.type)).append("</td>")
                oneTableContent.append("<td>").append(escapeHtml(columnInfo.nullAble)).append("</td>")
                oneTableContent.append("<td>").append(escapeHtml(columnInfo.defaultValue)).append("</td>")
                oneTableContent.append("<td>").append(escapeHtml(columnInfo.comment)).append("</td>")
                oneTableContent.append("<td>").append(escapeHtml(columnInfo.enumValue)).append("</td>")
                oneTableContent.append("</tr>")
            }
            oneTableContent.append("</tbody>")
            oneTableContent.append("</table>")
            htmlBuilder.append(oneTableContent)
        }
        htmlBuilder.append("</body></html>")
        return htmlBuilder.toString()
    }

    private fun escapeHtml(value: String?): String {
        if (value == null) {
            return ""
        }
        return value.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;")
    }

}
