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
    fun load(selectedTables: List<TableInfo>, needFilterDefField: Boolean): List<AggTable> {
        progressIndicator.text = "正在查询数据字典"
        progressIndicator.isIndeterminate = selectedTables.isEmpty()
        val engine = DbUtil.getEngine(connection)
        val result = ArrayList<AggTable>(selectedTables.size)
        for (batch in selectedTables.chunked(100)) {
            progressIndicator.checkCanceled()
            progressIndicator.text = "正在查询数据字典 (${result.size + 1}–${result.size + batch.size}/${selectedTables.size})"
            val names = batch.map { checkNotNull(it.tableName) }
            val columns = engine.loadColumnBatch(connection, names.distinct(), needFilterDefField, progressIndicator)
            batch.forEachIndexed { index, table ->
                result.add(AggTable().apply {
                    tableInfo = table
                    columnInfoList = columns.getValue(names[index])
                })
            }
            progressIndicator.fraction = result.size.toDouble() / selectedTables.size
        }
        return result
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
