package com.tanner.datadictionary.tool

import com.tanner.datadictionary.entity.AggTable
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class MarkdownBuilder : IExportBuilder {

    @Throws(Exception::class)
    override fun build(aggTableList: List<AggTable>, exportDirPath: String) {
        val filePath = Path.of(exportDirPath, "datadictionary.md").toString()
        val markdownContent = getMarkdownContent(aggTableList)
        Files.writeString(Path.of(filePath), markdownContent, StandardCharsets.UTF_8)
    }

    private fun getMarkdownContent(aggTableList: List<AggTable>): String {
        val markdownContent = StringBuilder()
        val res1 = "|:------:|:------:|:------:|:------:|:------:|:------:|:------:|" + "\n"
        for (aggTable in aggTableList) {
            val index = aggTableList.indexOf(aggTable) + 1
            val tableInfo = checkNotNull(aggTable.tableInfo)
            val columnInfoList = checkNotNull(aggTable.columnInfoList)
            val oneTableContent = StringBuilder()
            oneTableContent.append("## ").append(index).append(".").append(tableInfo.tableName).append(" ").append(tableInfo.comment).append("\n\n").append("|序列|列名|类型|可空|默认值|注释|枚举|").append("\n")
            oneTableContent.append(res1)
            //拼接列
            for (columnInfo in columnInfoList) {
                oneTableContent.append("|").append(columnInfo.columnId).append("|")
                    .append(escapeCell(columnInfo.columnName)).append("|")
                    .append(escapeCell(columnInfo.type)).append("|")
                    .append(escapeCell(columnInfo.nullAble)).append("|")
                    .append(escapeCell(columnInfo.defaultValue)).append("|")
                    .append(escapeCell(columnInfo.comment)).append("|")
                    .append(escapeCell(columnInfo.enumValue)).append("|").append("\n")
            }
            markdownContent.append(oneTableContent)
        }
        markdownContent.insert(0, "[TOC]\n")
        return markdownContent.toString()
    }

    companion object {

        @JvmStatic
        fun escapeCell(value: String?): String {
            if (value == null) {
                return ""
            }
            return value.replace("\\", "\\\\")
                .replace("|", "\\|")
                .replace("\r\n", "<br>")
                .replace("\n", "<br>")
                .replace("\r", "<br>")
        }
    }

}
