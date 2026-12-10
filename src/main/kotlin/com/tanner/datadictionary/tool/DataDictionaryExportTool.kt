package com.tanner.datadictionary.tool

import com.intellij.openapi.progress.ProgressIndicator
import com.tanner.base.DbUtil
import com.tanner.datadictionary.entity.AggTable
import com.tanner.datadictionary.entity.TableInfo
import java.sql.Connection

class DataDictionaryExportTool() {

    private lateinit var connection: Connection
    private lateinit var progressIndicator: ProgressIndicator

    constructor(connection: Connection, progressIndicator: ProgressIndicator) : this() {
        this.connection = connection
        this.progressIndicator = progressIndicator
    }

    @Throws(Exception::class)
    fun export(exportDirPath: String, selectedTables: List<TableInfo>, exportAs: String, needFilterDefField: Boolean) {
        progressIndicator.text = "正在查询数据字典"
        progressIndicator.isIndeterminate = selectedTables.isEmpty()
        val aggTableList = buildAggTables(selectedTables, needFilterDefField)
        progressIndicator.text = "正在组装导出数据"
        val exportBuilder = getExportBuilder(exportAs)
            ?: throw IllegalArgumentException("不支持的导出格式: $exportAs")
        exportBuilder.build(aggTableList, exportDirPath)
        progressIndicator.fraction = 1.0
    }

    private fun buildAggTables(selectedTables: List<TableInfo>, needFilterDefField: Boolean): List<AggTable> {
        val aggTableList = ArrayList<AggTable>()
        val engine = DbUtil.getEngine(connection)
        for (selectedTable in selectedTables) {
            val currentIndex = selectedTables.indexOf(selectedTable) + 1
            progressIndicator.checkCanceled()
            progressIndicator.text = "正在查询数据字典(" + currentIndex + "/" + selectedTables.size + ")"
            val aggTable = AggTable()
            aggTable.tableInfo = selectedTable
            val columnInfoList = engine.getAllColumnInfo(
                connection, checkNotNull(selectedTable.tableName), needFilterDefField,
                progressIndicator
            )
            aggTable.columnInfoList = columnInfoList
            aggTableList.add(aggTable)
            progressIndicator.fraction = currentIndex.toDouble() / selectedTables.size
        }
        return aggTableList
    }

    private fun getExportBuilder(exportAs: String): IExportBuilder? {
        return when (exportAs) {
            "pdf" -> PdfBuilder()
            "markdown" -> MarkdownBuilder()
            "html" -> HtmlBuilder()
            else -> null
        }
    }

}
