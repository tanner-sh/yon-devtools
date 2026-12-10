package com.tanner.datadictionary.engine

import com.intellij.openapi.progress.ProgressIndicator
import com.tanner.base.BusinessException
import com.tanner.base.DbUtil
import com.tanner.datadictionary.entity.ColumnInfo
import com.tanner.datadictionary.entity.TableInfo
import java.sql.Connection
import java.sql.SQLException
import java.util.regex.Pattern

class MySqlEngine : IEngine {

    @Throws(BusinessException::class)
    override fun getAllTableInfo(
        connection: Connection, userName: String?,
        tableNamePattern: Array<String>?,
        indicator: ProgressIndicator?
    ): List<TableInfo> {
        val catalog = getCatalog(connection)
        val sql = StringBuilder(
            "SELECT TABLE_NAME, TABLE_COMMENT FROM information_schema.TABLES "
                    + "WHERE TABLE_SCHEMA = ? AND TABLE_TYPE = 'BASE TABLE'"
        )
        val parameters = ArrayList<Any>()
        parameters.add(catalog)
        if (!tableNamePattern.isNullOrEmpty()) {
            sql.append(" AND (1 = 2")
            repeat(tableNamePattern.size) {
                sql.append(" OR UPPER(TABLE_NAME) LIKE ?")
            }
            sql.append(")")
            for (pattern in tableNamePattern) {
                parameters.add(pattern.uppercase())
            }
        }
        sql.append(" ORDER BY TABLE_NAME")

        val tables = ArrayList<TableInfo>()
        for (row in DbUtil.executeQuery(connection, sql.toString(), parameters, indicator)) {
            val tableName = row["TABLE_NAME"]?.toString() ?: ""
            tables.add(TableInfo(tableName, row["TABLE_COMMENT"]?.toString() ?: ""))
        }
        NcTableComments.apply(connection, tables, indicator)
        return tables
    }

    @Throws(BusinessException::class)
    override fun getAllColumnInfo(
        connection: Connection, tableName: String,
        needFilterDefField: Boolean,
        indicator: ProgressIndicator?
    ): List<ColumnInfo> {
        val sql = ("SELECT COLUMN_NAME, ORDINAL_POSITION AS COLUMN_ID, "
                + "COLUMN_TYPE AS DATA_TYPE, IS_NULLABLE AS NULLABLE, "
                + "COLUMN_DEFAULT AS DATA_DEFAULT, COLUMN_COMMENT AS COMMENTS "
                + "FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION")
        val parameters = listOf<Any>(getCatalog(connection), tableName)
        val columns = ArrayList<ColumnInfo>()
        val defaultFieldPattern = Pattern.compile("^def\\d+$", Pattern.CASE_INSENSITIVE)
        for (row in DbUtil.executeQuery(connection, sql, parameters, indicator)) {
            val columnName = row["COLUMN_NAME"]?.toString() ?: ""
            if (needFilterDefField && defaultFieldPattern.matcher(columnName).matches()) {
                continue
            }
            val column = ColumnInfo()
            column.columnId = (row["COLUMN_ID"] as? Number)?.toInt() ?: 0
            column.setColumnName(columnName)
            column.setType(row["DATA_TYPE"]?.toString() ?: "")
            column.setNullAble(row["NULLABLE"]?.toString() ?: "")
            column.setDefaultValue(row["DATA_DEFAULT"]?.toString() ?: "")
            column.setComment(row["COMMENTS"]?.toString() ?: "")
            columns.add(column)
        }
        val enumValues = getEnumValuesFromMetadata(connection, tableName, indicator)
        for (column in columns) {
            column.enumValue = enumValues[column.columnName.uppercase()] ?: ""
        }
        return columns
    }

    @Throws(BusinessException::class)
    private fun getCatalog(connection: Connection): String {
        try {
            val catalog: String? = connection.catalog
            if (catalog.isNullOrBlank()) {
                throw BusinessException("无法确定当前 MySQL 数据库名称")
            }
            return catalog
        } catch (e: SQLException) {
            throw BusinessException("读取 MySQL 数据库名称失败: " + e.message)
        }
    }

    private fun getEnumValuesFromMetadata(
        connection: Connection,
        tableName: String,
        indicator: ProgressIndicator?
    ): Map<String, String> {
        val sql = ("SELECT P.NAME AS PROPERTY_NAME, E.VALUE AS ENUM_VALUE, "
                + "E.NAME AS ENUM_NAME FROM MD_PROPERTY P "
                + "JOIN MD_CLASS C ON C.ID = P.CLASSID "
                + "JOIN MD_ENUMVALUE E ON E.ID = P.DATATYPE "
                + "WHERE UPPER(C.DEFAULTTABLENAME) = ? ORDER BY P.NAME, E.VALUE")
        try {
            val rows = DbUtil.executeQuery(connection, sql, listOf<Any>(tableName.uppercase()), indicator)
            val valuesByColumn = HashMap<String, MutableList<String>>()
            for (row in rows) {
                val propertyName = row["PROPERTY_NAME"]?.toString() ?: ""
                if (propertyName.isBlank()) {
                    continue
                }
                valuesByColumn.getOrPut(propertyName.uppercase()) { ArrayList() }.add(
                    (row["ENUM_VALUE"]?.toString() ?: "") + "="
                            + (row["ENUM_NAME"]?.toString() ?: "") + ";"
                )
            }
            val result = HashMap<String, String>()
            valuesByColumn.forEach { (key, values) -> result[key] = values.joinToString("\n") }
            return result
        } catch (ignored: BusinessException) {
            return emptyMap()
        }
    }

}
