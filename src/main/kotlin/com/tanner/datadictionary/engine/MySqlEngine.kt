package com.tanner.datadictionary.engine

import com.intellij.openapi.progress.ProgressIndicator
import com.tanner.base.BusinessException
import com.tanner.base.DbUtil
import com.tanner.datadictionary.entity.ColumnInfo
import com.tanner.datadictionary.entity.TableInfo
import java.sql.Connection
import java.sql.SQLException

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
    override fun loadColumnBatch(
        connection: Connection, names: List<String>, needFilterDefField: Boolean, indicator: ProgressIndicator?
    ): Map<String, List<ColumnInfo>> {
        if (names.isEmpty()) return emptyMap()
        val batch = ColumnBatch(connection, names, needFilterDefField, indicator)
        val sql = "SELECT TABLE_NAME, COLUMN_NAME, ORDINAL_POSITION AS COLUMN_ID, " +
            "COLUMN_TYPE AS DATA_TYPE, IS_NULLABLE AS NULLABLE, " +
            "COLUMN_DEFAULT AS DATA_DEFAULT, COLUMN_COMMENT AS COMMENTS FROM information_schema.COLUMNS " +
            "WHERE TABLE_SCHEMA = ? AND TABLE_NAME IN (${batch.placeholders}) ORDER BY ORDINAL_POSITION"
        for (row in DbUtil.executeQuery(connection, sql, listOf(getCatalog(connection)) + names, indicator)) {
            batch.add(row, row["DATA_TYPE"]?.toString())
        }
        batch.applyEnums()
        return batch.columns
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
}
