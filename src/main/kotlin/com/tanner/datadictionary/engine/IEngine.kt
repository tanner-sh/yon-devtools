package com.tanner.datadictionary.engine

import com.intellij.openapi.progress.ProgressIndicator
import com.tanner.base.BusinessException
import com.tanner.datadictionary.entity.ColumnInfo
import com.tanner.datadictionary.entity.TableInfo
import java.sql.Connection

interface IEngine {

    @Throws(BusinessException::class)
    fun getAllTableInfo(
        connection: Connection, userName: String?,
        tableNamePattern: Array<String>?
    ): List<TableInfo> {
        return getAllTableInfo(connection, userName, tableNamePattern, null)
    }

    @Throws(BusinessException::class)
    fun getAllTableInfo(
        connection: Connection, userName: String?,
        tableNamePattern: Array<String>?,
        indicator: ProgressIndicator?
    ): List<TableInfo>

    @Throws(BusinessException::class)
    fun getAllColumnInfo(
        connection: Connection, tableName: String,
        needFilterDefField: Boolean
    ): List<ColumnInfo> {
        return getAllColumnInfo(connection, tableName, needFilterDefField, null)
    }

    @Throws(BusinessException::class)
    fun getAllColumnInfo(
        connection: Connection, tableName: String,
        needFilterDefField: Boolean,
        indicator: ProgressIndicator?
    ): List<ColumnInfo> {
        return loadColumnBatch(connection, listOf(tableName), needFilterDefField, indicator).getValue(tableName)
    }

    @Throws(BusinessException::class)
    fun loadColumnBatch(
        connection: Connection, names: List<String>, needFilterDefField: Boolean, indicator: ProgressIndicator?
    ): Map<String, List<ColumnInfo>>
}
