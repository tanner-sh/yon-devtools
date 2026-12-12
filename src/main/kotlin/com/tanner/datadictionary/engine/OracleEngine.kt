package com.tanner.datadictionary.engine

import com.intellij.openapi.progress.ProgressIndicator
import com.tanner.base.BusinessException
import com.tanner.base.DbUtil
import com.tanner.datadictionary.entity.ColumnInfo
import com.tanner.datadictionary.entity.TableInfo
import java.math.BigDecimal
import java.sql.Connection
import java.util.Locale
import java.util.regex.Pattern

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
    override fun getAllColumnInfo(
        connection: Connection, tableName: String,
        needFilterDefField: Boolean,
        indicator: ProgressIndicator?
    ): List<ColumnInfo> {
        val columnInfoList = ArrayList<ColumnInfo>()
        val querySql = StringBuilder(
            "select COLUMN_NAME, COLUMN_ID, DATA_TYPE, DATA_LENGTH, DATA_PRECISION, DATA_SCALE, CHAR_LENGTH, CHAR_USED, NULLABLE, DATA_DEFAULT"
        )
        querySql.append(" from USER_TAB_COLUMNS where TABLE_NAME = ? ORDER BY COLUMN_ID")
        val queryResult = DbUtil.executeQuery(
            connection, querySql.toString(), listOf<Any>(tableName), indicator
        )
        for (rowMap in queryResult) {
            val columnInfo = ColumnInfo()
            columnInfo.columnId = (rowMap["COLUMN_ID"] as Number).toInt()
            columnInfo.setColumnName(rowMap["COLUMN_NAME"] as String?)
            columnInfo.setType(
                formatOracleColumnType(
                    rawType = rowMap["DATA_TYPE"] as String?,
                    dataLength = toIntOrNull(rowMap["DATA_LENGTH"]),
                    dataPrecision = toIntOrNull(rowMap["DATA_PRECISION"]),
                    dataScale = toIntOrNull(rowMap["DATA_SCALE"]),
                    charLength = toIntOrNull(rowMap["CHAR_LENGTH"]),
                    charUsed = rowMap["CHAR_USED"]?.toString()
                )
            )
            columnInfo.setNullAble(rowMap["NULLABLE"] as String?)
            columnInfo.setDefaultValue(rowMap["DATA_DEFAULT"] as String?)
            columnInfoList.add(columnInfo)
        }
        if (needFilterDefField) {//过滤自定义字段
            val pattern = Pattern.compile("^def\\d+")
            columnInfoList.removeAll { columnInfo ->
                pattern.matcher(columnInfo.columnName.lowercase(Locale.getDefault())).matches()
            }
        }
        // 先从 USER_COL_COMMENTS 获取数据库列注释打底，再用 MD_COLUMN 中非空的元数据备注逐列覆盖
        val dbCommentMap = HashMap<String, String>()
        val commentSql = "SELECT COLUMN_NAME, COMMENTS FROM USER_COL_COMMENTS WHERE TABLE_NAME = ?"
        val commentRows = DbUtil.executeQuery(
            connection, commentSql, listOf<Any>(tableName), indicator
        )
        for (rowMap in commentRows) {
            val columnName = (rowMap["COLUMN_NAME"] as String?)?.trim()
            val comments = rowMap["COMMENTS"] as String?
            if (!columnName.isNullOrEmpty() && !comments.isNullOrEmpty()) {
                dbCommentMap[columnName.uppercase(Locale.getDefault())] = comments
            }
        }

        val mdCommentMap = HashMap<String, String>()
        val mdComments = getColumnCommentsFromMD(connection, tableName, indicator)
        for (rowMap in mdComments) {
            val name = (rowMap["NAME"] as String?)?.trim()
            val displayname = rowMap["DISPLAYNAME"] as String?
            if (!name.isNullOrEmpty() && !displayname.isNullOrBlank()) {
                mdCommentMap[name.uppercase(Locale.getDefault())] = displayname
            }
        }

        for (columnInfo in columnInfoList) {
            val colKey = columnInfo.columnName.uppercase(Locale.getDefault())
            val resolvedComment = mdCommentMap[colKey] ?: dbCommentMap[colKey]
            if (resolvedComment != null) {
                columnInfo.setComment(resolvedComment)
            }
        }
        // 从元数据中获取枚举信息
        val enumValues = getEnumValuesFromMD(connection, tableName, indicator)
        for (columnInfo in columnInfoList) {
            columnInfo.enumValue = enumValues[columnInfo.columnName.uppercase()] ?: ""
        }
        return columnInfoList
    }

    private fun getColumnCommentsFromMD(
        connection: Connection,
        tableName: String,
        indicator: ProgressIndicator?
    ): List<Map<String, Any?>> {
        return try {
            DbUtil.executeQuery(
                connection,
                "SELECT NAME,DISPLAYNAME FROM MD_COLUMN WHERE UPPER(TABLEID) = ?",
                listOf<Any>(tableName.uppercase(Locale.getDefault())), indicator
            )
        } catch (ignored: BusinessException) {
            emptyList()
        }
    }

    private fun getEnumValuesFromMD(
        connection: Connection, tableName: String,
        indicator: ProgressIndicator?
    ): Map<String, String> {
        //TODO 这个sql有点问题 元数据字段不一定是和数据库字段名一致的
        val querySql = ("SELECT P.NAME AS PROPERTY_NAME, E.VALUE AS ENUM_VALUE, "
                + "E.NAME AS ENUM_NAME FROM MD_PROPERTY P "
                + "JOIN MD_CLASS C ON C.ID = P.CLASSID "
                + "JOIN MD_ENUMVALUE E ON E.ID = P.DATATYPE "
                + "WHERE UPPER(C.DEFAULTTABLENAME) = ? ORDER BY P.NAME, E.VALUE")
        try {
            val valuesByColumn = HashMap<String, MutableList<String>>()
            for (row in DbUtil.executeQuery(
                connection, querySql,
                listOf<Any>(tableName.uppercase()), indicator
            )) {
                val propertyName = row["PROPERTY_NAME"]?.toString() ?: ""
                if (propertyName.isBlank()) {
                    continue
                }
                val value = row["ENUM_VALUE"]?.toString() ?: ""
                val name = row["ENUM_NAME"]?.toString() ?: ""
                valuesByColumn.getOrPut(propertyName.uppercase()) { ArrayList() }.add("$value=$name;")
            }
            val result = HashMap<String, String>()
            valuesByColumn.forEach { (key, values) -> result[key] = values.joinToString("\n") }
            return result
        } catch (ignored: BusinessException) {
            return emptyMap()
        }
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
