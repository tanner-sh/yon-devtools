package com.tanner.datadictionary.tool

import com.intellij.openapi.progress.ProgressIndicator
import com.tanner.base.DbUtil
import com.tanner.datadictionary.entity.AggTable
import com.tanner.datadictionary.entity.TableInfo
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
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
        @JvmOverloads
        fun write(tables: List<AggTable>, directory: Path, format: String, indicator: ProgressIndicator? = null) {
            writeTo(tables, outputPath(directory, "datadictionary", format), format, indicator, true)
        }

        @JvmStatic
        fun outputPath(directory: Path, name: String, format: String): Path {
            val ext = when (format) {
                "pdf", "html" -> format
                "markdown" -> "md"
                else -> throw IllegalArgumentException("不支持的导出格式: $format")
            }
            val base = name.trim().replace(Regex("(?i)\\.(pdf|md|html)$"), "")
            require(base.isNotBlank() && base !in listOf(".", "..") &&
                base.none { it.isISOControl() || it in "/\\:*?\"<>|" }) { "请输入有效文件名，不要包含目录或特殊字符" }
            return directory.resolve("$base.$ext")
        }

        @JvmStatic
        fun writeTo(tables: List<AggTable>, target: Path, format: String, indicator: ProgressIndicator?, replace: Boolean) {
            val renderer = DictionaryRenderer(tables, indicator)
            when (format) {
                "html" -> writeText(target, replace, renderer::renderHtml)
                "markdown" -> writeText(target, replace, renderer::renderMarkdown)
                "pdf" -> JcefPdfExporter.export(target, replace, renderer::renderHtml)
                else -> throw IllegalArgumentException("不支持的导出格式: $format")
            }
        }

        internal fun publish(temp: Path, target: Path, replace: Boolean) {
            if (replace && Files.isRegularFile(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.move(temp, target)
            }
        }

        private fun writeText(target: Path, replace: Boolean, render: (Appendable) -> Unit) {
            val temp = Files.createTempFile(target.toAbsolutePath().parent, ".datadictionary-", ".tmp")
            try {
                Files.newBufferedWriter(temp).use(render)
                publish(temp, target, replace)
            } finally {
                Files.deleteIfExists(temp)
            }
        }
    }
}
