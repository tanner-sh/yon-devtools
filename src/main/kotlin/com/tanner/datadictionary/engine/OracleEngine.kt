package com.tanner.datadictionary.engine

import com.intellij.openapi.progress.ProgressIndicator
import com.tanner.base.BusinessException
import com.tanner.base.DbUtil
import com.tanner.datadictionary.entity.ColumnInfo
import com.tanner.datadictionary.entity.TableInfo
import java.sql.Connection
import java.util.Locale

class OracleEngine : IEngine {

    @Throws(BusinessException::class)
    override fun getAllTableInfo(
        connection: Connection, userName: String?,
        tableNamePattern: Array<String>?,
        indicator: ProgressIndicator?
    ): List<TableInfo> {
        val tableInfoList = ArrayList<TableInfo>()
        val querySql = StringBuilder("select TABLE_NAME,COMMENTS from USER_TAB_COMMENTS WHERE 1=1")
        val parameters = ArrayList<Any>()
        if (!tableNamePattern.isNullOrEmpty()) {
            querySql.append(" AND ( 1 = 2 ")
            for (key in tableNamePattern) {
                querySql.append(" or upper(TABLE_NAME) LIKE ?")
                parameters.add(key.uppercase())
            }
            querySql.append(" ) ")
        }
        querySql.append(" ORDER BY TABLE_NAME")
        val queryResult = DbUtil.executeQuery(connection, querySql.toString(), parameters, indicator)
        for (stringObjectMap in queryResult) {
            val tableName = stringObjectMap["TABLE_NAME"] as String?
            tableInfoList.add(TableInfo(tableName, stringObjectMap["COMMENTS"] as String?))
        }
        NcTableComments.apply(connection, tableInfoList, indicator)
        return tableInfoList
    }

    @Throws(BusinessException::class)
    override fun loadColumnBatch(
        connection: Connection, names: List<String>, needFilterDefField: Boolean, indicator: ProgressIndicator?
    ): Map<String, List<ColumnInfo>> {
        if (names.isEmpty()) return emptyMap()
        val batch = ColumnBatch(connection, names, needFilterDefField, indicator)
        val sql = "SELECT TABLE_NAME, COLUMN_NAME, COLUMN_ID, DATA_TYPE, DATA_LENGTH, DATA_PRECISION, " +
            "DATA_SCALE, CHAR_LENGTH, CHAR_USED, NULLABLE, DATA_DEFAULT FROM USER_TAB_COLUMNS " +
            "WHERE TABLE_NAME IN (${batch.placeholders}) ORDER BY COLUMN_ID"
        for (row in DbUtil.executeQuery(connection, sql, names, indicator)) {
            val type = formatOracleColumnType(
                row["DATA_TYPE"] as String?, toIntOrNull(row["DATA_LENGTH"]), toIntOrNull(row["DATA_PRECISION"]),
                toIntOrNull(row["DATA_SCALE"]), toIntOrNull(row["CHAR_LENGTH"]), row["CHAR_USED"]?.toString()
            )
            batch.add(row, type)
        }

        val comments = DbUtil.executeQuery(
            connection, "SELECT TABLE_NAME, COLUMN_NAME, COMMENTS FROM USER_COL_COMMENTS " +
                "WHERE TABLE_NAME IN (${batch.placeholders})", names, indicator
        ).associate { (batch.table(it) to it["COLUMN_NAME"]?.toString()) to it["COMMENTS"]?.toString() }
        val overrides = HashMap<Pair<String, String>, String>()
        for (row in batch.metadata(
            "SELECT UPPER(TABLEID) AS TABLE_NAME, NAME, DISPLAYNAME FROM MD_COLUMN " +
                "WHERE UPPER(TABLEID) IN (${batch.placeholders})"
        )) {
            val name = row["NAME"]?.toString()?.trim() ?: continue
            val display = row["DISPLAYNAME"]?.toString()?.takeIf { it.isNotBlank() } ?: continue
            overrides[batch.table(row).uppercase() to name.uppercase()] = display
        }
        for ((table, columns) in batch.columns) {
            val key = table.uppercase()
            for (column in columns) {
                column.setComment(overrides[key to column.columnName.uppercase()] ?: comments[table to column.columnName])
            }
        }
        batch.applyEnums()
        return batch.columns
    }

    companion object {
        private fun toIntOrNull(value: Any?): Int? {
            return when (value) {
                is Number -> value.toInt()
                is String -> value.trim().toIntOrNull()
                else -> null
            }
        }

        @JvmStatic
        fun formatOracleColumnType(
            rawType: String?,
            dataLength: Int?,
            dataPrecision: Int?,
            dataScale: Int?,
            charLength: Int?,
            charUsed: String?
        ): String? {
            val trimmed = rawType?.trim() ?: return null
            if (trimmed.isEmpty() || trimmed.contains('(')) {
                return trimmed
            }
            return when (val upper = trimmed.uppercase(Locale.ROOT)) {
                "VARCHAR2", "VARCHAR", "CHAR" -> {
                    val isCharSemantics = charUsed?.trim()?.equals("C", ignoreCase = true) == true
                    val len = if (isCharSemantics) (charLength ?: dataLength) else (dataLength ?: charLength)
                    if (len != null && len > 0) {
                        if (isCharSemantics) "$upper($len CHAR)" else "$upper($len)"
                    } else {
                        trimmed
                    }
                }
                "NVARCHAR2", "NCHAR" -> {
                    val len = (charLength?.takeIf { it > 0 }) ?: dataLength
                    if (len != null && len > 0) "$upper($len)" else trimmed
                }
                "RAW" -> {
                    if (dataLength != null && dataLength > 0) "$upper($dataLength)" else trimmed
                }
                "NUMBER" -> {
                    when {
                        dataPrecision != null -> {
                            if (dataScale != null && dataScale != 0) {
                                "NUMBER($dataPrecision,$dataScale)"
                            } else {
                                "NUMBER($dataPrecision)"
                            }
                        }
                        dataScale != null -> "NUMBER(*,$dataScale)"
                        else -> trimmed
                    }
                }
                "FLOAT" -> {
                    if (dataPrecision != null && dataPrecision > 0) "FLOAT($dataPrecision)" else trimmed
                }
                else -> trimmed
            }
        }
    }

}
