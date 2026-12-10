package com.tanner.devconfig.ui

import com.intellij.openapi.project.Project
import com.tanner.dbdriver.entity.DatabaseDriverInfo
import com.tanner.dbdriver.entity.DriverInfo
import com.tanner.prop.entity.DataSourceMeta
import java.util.LinkedHashMap
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JTextField

/**
 * Decoupled contract for any UI component or dialog hosting UAP datasource state,
 * completely independent of DialogWrapper or string-keyed component maps.
 */
interface DataSourceViewHost {
    val projectContext: Project?
    val isHostDisposed: Boolean
    val requirePropXmlFile: Boolean

    fun resolveHomePath(): String?

    fun getDatabaseDriverInfoMap(): MutableMap<String, DatabaseDriverInfo>
    fun getDataSourceMetaMap(): LinkedHashMap<String, DataSourceMeta>
    fun getDriverInfoMap(): MutableMap<String, DriverInfo>

    var currMeta: DataSourceMeta?

    fun beginDataSourceLoad(): Long
    fun markDataSourcesLoaded(homePath: String?, propXml: ByteArray?)
    fun getLoadedPropXml(): ByteArray?
    fun isDataSourceLoadedFor(homePath: String?): Boolean
    fun isCurrentDataSourceLoad(version: Long): Boolean

    var isDataSourceLoading: Boolean
    fun setControlsEnabled(enabled: Boolean)
    fun reportDataSourceLoadStatus(message: String?, error: Boolean)

    fun databaseBox(): JComboBox<String>
    fun databaseTypeBox(): JComboBox<String>
    fun driverBox(): JComboBox<String>
    fun hostField(): JTextField
    fun portField(): JTextField
    fun databaseNameField(): JTextField
    fun oidField(): JTextField
    fun userField(): JTextField
    fun passwordField(): JTextField
    fun baseDataSourceCheckBox(): JCheckBox?
    fun developmentDataSourceCheckBox(): JCheckBox?
}
