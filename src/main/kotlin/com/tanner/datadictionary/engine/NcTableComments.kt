package com.tanner.datadictionary.engine

import com.intellij.openapi.progress.ProgressIndicator
import com.tanner.base.BusinessException
import com.tanner.base.DbUtil
import com.tanner.datadictionary.entity.TableInfo
import java.sql.Connection
import kotlin.math.min

internal object NcTableComments {

    // Keep IN lists below the Oracle 1000-expression limit for both engines.
    private const val BATCH_SIZE = 900

    fun apply(
        connection: Connection, tables: List<TableInfo>,
        indicator: ProgressIndicator?
    ) {
        for (start in tables.indices step BATCH_SIZE) {
            val batch = tables.subList(start, min(start + BATCH_SIZE, tables.size))
            val parameters = ArrayList<Any>(batch.size)
            for (table in batch) {
                parameters.add(key(table.tableName))
            }
            val placeholders = List(parameters.size) { "?" }.joinToString(",")
            val sql = ("SELECT UPPER(DEFAULTTABLENAME) AS TABLE_NAME, "
                    + "MAX(DISPLAYNAME) AS DISPLAYNAME FROM MD_CLASS "
                    + "WHERE UPPER(DEFAULTTABLENAME) IN (" + placeholders + ") "
                    + "GROUP BY UPPER(DEFAULTTABLENAME)")
            val comments = HashMap<String, String>()
            try {
                for (row in DbUtil.executeQuery(connection, sql, parameters, indicator)) {
                    val displayName = row["DISPLAYNAME"]?.toString() ?: ""
                    if (displayName.isNotEmpty()) {
                        comments[key(row["TABLE_NAME"])] = displayName
                    }
                }
            } catch (ignored: BusinessException) {
                // Plain schemas may lack MD_CLASS. Keep the database's own table comments.
                return
            }
            for (table in batch) {
                val comment = comments[key(table.tableName)]
                if (comment != null) {
                    table.setComment(comment)
                }
            }
        }
    }

    private fun key(tableName: Any?): String {
        return (tableName?.toString() ?: "").uppercase()
    }
}
