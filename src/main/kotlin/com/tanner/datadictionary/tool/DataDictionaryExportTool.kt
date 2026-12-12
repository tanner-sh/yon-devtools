package com.tanner.datadictionary.tool

import com.intellij.openapi.progress.ProgressIndicator
import com.tanner.base.DbUtil
import com.tanner.datadictionary.entity.AggTable
import com.tanner.datadictionary.entity.TableInfo
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection

class DataDictionaryExportTool(
    private val connection: Connection,
    private val progressIndicator: ProgressIndicator
) {
    @Throws(Exception::class)
    fun export(exportDirPath: String, selectedTables: List<TableInfo>, exportAs: String, needFilterDefField: Boolean) {
        progressIndicator.text = "正在查询数据字典"
        progressIndicator.isIndeterminate = selectedTables.isEmpty()
        val engine = DbUtil.getEngine(connection)
        val tables = selectedTables.mapIndexed { index, table ->
            progressIndicator.checkCanceled()
            progressIndicator.text = "正在查询数据字典(${index + 1}/${selectedTables.size})"
            val columns = engine.getAllColumnInfo(
                connection, checkNotNull(table.tableName), needFilterDefField, progressIndicator
            )
            progressIndicator.fraction = (index + 1).toDouble() / selectedTables.size
            AggTable().apply {
                tableInfo = table
                columnInfoList = columns
            }
        }
        progressIndicator.checkCanceled()
        progressIndicator.text = "正在组装导出数据"
        write(tables, Path.of(exportDirPath), exportAs)
        progressIndicator.fraction = 1.0
    }

    companion object {
        @JvmStatic
        fun write(tables: List<AggTable>, directory: Path, format: String) {
            val renderer = DictionaryRenderer(tables)
            when (format) {
                "html" -> Files.writeString(directory.resolve("datadictionary.html"), renderer.renderHtml())
                "markdown" -> Files.writeString(directory.resolve("datadictionary.md"), renderer.renderMarkdown())
                "pdf" -> JcefPdfExporter.export(renderer.renderHtml(), directory.resolve("datadictionary.pdf"))
                else -> throw IllegalArgumentException("不支持的导出格式: $format")
            }
        }
    }
}
