package com.tanner.datadictionary.engine

import com.intellij.openapi.progress.ProgressIndicator
import com.tanner.base.BusinessException
import com.tanner.base.DbUtil
import com.tanner.datadictionary.entity.ColumnInfo
import java.sql.Connection

/** Database identifiers retain their exact case. NC metadata is keyed by uppercase names. */
internal class ColumnBatch(
    private val connection: Connection,
    private val names: List<String>,
    private val filterDefaults: Boolean,
    private val indicator: ProgressIndicator?
) {
    val placeholders = names.joinToString(",") { "?" }
    val columns = names.associateWith { ArrayList<ColumnInfo>() }

    fun table(row: Map<String, Any?>): String = row["TABLE_NAME"]?.toString() ?: names.single()

    fun add(row: Map<String, Any?>, type: String?) {
        val name = row["COLUMN_NAME"]?.toString().orEmpty()
        if (filterDefaults && DEFAULT_FIELD.matches(name)) return
        columns.getValue(table(row)).add(
            ColumnInfo(
                (row["COLUMN_ID"] as Number).toInt(), name, type, row["NULLABLE"]?.toString(),
                row["DATA_DEFAULT"]?.toString(), row["COMMENTS"]?.toString(), ""
            )
        )
    }

    fun metadata(sql: String): List<Map<String, Any?>> = try {
        DbUtil.executeQuery(connection, sql, names.map { it.uppercase() }, indicator)
    } catch (_: BusinessException) {
        // Non-NC schemas may not have metadata tables.
        emptyList()
    }

    fun applyEnums() {
        val rows = metadata(
            "SELECT UPPER(C.DEFAULTTABLENAME) AS TABLE_NAME, P.NAME AS PROPERTY_NAME, " +
                "E.VALUE AS ENUM_VALUE, E.NAME AS ENUM_NAME FROM MD_PROPERTY P " +
                "JOIN MD_CLASS C ON C.ID = P.CLASSID JOIN MD_ENUMVALUE E ON E.ID = P.DATATYPE " +
                "WHERE UPPER(C.DEFAULTTABLENAME) IN ($placeholders) ORDER BY P.NAME, E.VALUE"
        )
        val values = HashMap<Pair<String, String>, StringBuilder>()
        for (row in rows) {
            val name = row["PROPERTY_NAME"]?.toString().orEmpty()
            if (name.isBlank()) continue
            val key = table(row).uppercase() to name.uppercase()
            val text = values.getOrPut(key) { StringBuilder() }
            if (text.isNotEmpty()) text.append('\n')
            text.append(row["ENUM_VALUE"] ?: "").append('=').append(row["ENUM_NAME"] ?: "").append(';')
        }
        if (values.isEmpty()) return
        for ((table, fields) in columns) {
            val key = table.uppercase()
            for (field in fields) {
                field.enumValue = values[key to field.columnName.uppercase()]?.toString().orEmpty()
            }
        }
    }

    private companion object {
        val DEFAULT_FIELD = Regex("^def[0-9]+$", RegexOption.IGNORE_CASE)
    }
}
