package com.tanner.devconfig.util

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.util.text.StringUtil
import com.tanner.base.BusinessException
import com.tanner.dbdriver.entity.DatabaseDriverInfo
import com.tanner.dbdriver.entity.DriverInfo
import com.tanner.devconfig.ui.DataSourceViewHost
import com.tanner.prop.entity.DataSourceMeta
import com.tanner.prop.entity.ToolUtils
import com.tanner.prop.xml.PropXml
import com.tanner.ui.UapNotifications
import java.nio.file.Files
import java.nio.file.Path
import java.text.MessageFormat
import java.util.Objects
import javax.swing.DefaultComboBoxModel
import javax.swing.JComboBox

/**
 * 数据源只读加载与连接参数解析工具类（所有 prop.xml 修改均交由 NC Home 自带 SysConfig 处理）
 */
object DataSourceUtil {

    @JvmStatic
    fun initDataSource(host: DataSourceViewHost) {
        host.beginDataSourceLoad()
        val homePath = host.resolveHomePath()
        if (homePath == null || StringUtil.isEmptyOrSpaces(homePath)) {
            return
        }
        try {
            val snapshot = loadDataSourceSnapshot(homePath)
            applyDataSourceSnapshot(host, snapshot)
            host.markDataSourcesLoaded(homePath, snapshot.propXml)
            host.reportDataSourceLoadStatus(formatLoadedSummary(snapshot), false)
        } catch (exception: Exception) {
            host.reportDataSourceLoadStatus("加载数据源配置失败：" + exception.message, true)
        }
    }

    @JvmStatic
    fun initDataSourceAsync(host: DataSourceViewHost) {
        val loadVersion = host.beginDataSourceLoad()
        val homePath = host.resolveHomePath()
        if (homePath == null || StringUtil.isEmptyOrSpaces(homePath)) {
            setLoading(host, false)
            host.reportDataSourceLoadStatus("请选择有效的 NC Home 目录", false)
            return
        }
        setLoading(host, true)
        host.reportDataSourceLoadStatus("正在读取数据源配置…", false)
        ApplicationManager.getApplication().executeOnPooledThread {
            var snapshot: DataSourceSnapshot? = null
            var failure: Exception? = null
            try {
                val loaded = loadDataSourceSnapshot(homePath)
                snapshot = loaded
                if (host.requirePropXmlFile && loaded.propXml == null) {
                    throw BusinessException("未找到 $homePath/ierp/bin/prop.xml（可点击“启动 SysConfig 配置”创建）")
                }
            } catch (exception: Exception) {
                failure = exception
            }
            val finalSnapshot = snapshot
            val finalFailure = failure
            ApplicationManager.getApplication().invokeLater({
                if (host.isHostDisposed || host.projectContext?.isDisposed == true) {
                    return@invokeLater
                }
                if (!host.isCurrentDataSourceLoad(loadVersion)) {
                    return@invokeLater
                }
                if (homePath != host.resolveHomePath()) {
                    setLoading(host, false)
                    return@invokeLater
                }
                try {
                    if (finalFailure != null) {
                        host.reportDataSourceLoadStatus(finalFailure.message, true)
                    } else if (finalSnapshot != null) {
                        applyDataSourceSnapshot(host, finalSnapshot)
                        if (host.isCurrentDataSourceLoad(loadVersion)) {
                            host.markDataSourcesLoaded(homePath, finalSnapshot.propXml)
                            host.reportDataSourceLoadStatus(formatLoadedSummary(finalSnapshot), false)
                        }
                    }
                } catch (exception: RuntimeException) {
                    host.reportDataSourceLoadStatus("更新数据源界面失败：" + exception.message, true)
                } finally {
                    if (host.isCurrentDataSourceLoad(loadVersion)) {
                        setLoading(host, false)
                    }
                }
            }, ModalityState.any())
        }
    }

    private fun formatLoadedSummary(snapshot: DataSourceSnapshot): String {
        val undecodedCount = snapshot.sourceMetas.count { !it.isPasswordDecoded }
        return if (undecodedCount > 0) {
            "已加载 ${snapshot.sourceMetas.size} 个数据源（其中 $undecodedCount 个密码需在连库时手动确认）"
        } else {
            "已加载 ${snapshot.sourceMetas.size} 个数据源"
        }
    }

    private fun loadDataSourceSnapshot(homePath: String): DataSourceSnapshot {
        val propXml = PropXml()
        val driverInfos: Array<DatabaseDriverInfo>? = runCatching {
            propXml.getDriverSet(homePath).database
        }.getOrElse { err ->
            val propFile = Path.of(homePath, "ierp", "bin", "prop.xml")
            if (!Files.exists(propFile)) {
                throw err
            }
            null
        }
        var sourceMetas: Array<DataSourceMeta> = emptyArray()
        val file = Path.of(homePath, "ierp", "bin", "prop.xml")
        var content: ByteArray? = null
        if (Files.exists(file)) {
            val bytes = Files.readAllBytes(file)
            content = bytes
            sourceMetas = propXml.getDSMetaWithDesign(bytes, homePath)
        }
        return DataSourceSnapshot(driverInfos, sourceMetas, content)
    }

    private fun applyDataSourceSnapshot(host: DataSourceViewHost, snapshot: DataSourceSnapshot) {
        host.getDatabaseDriverInfoMap().clear()
        host.getDriverInfoMap().clear()
        host.getDataSourceMetaMap().clear()
        host.currMeta = null
        host.databaseTypeBox().model = DefaultComboBoxModel()
        host.driverBox().model = DefaultComboBoxModel()
        host.databaseBox().model = DefaultComboBoxModel()
        fillCombo(host.databaseTypeBox(), snapshot.driverInfos, host)
        fillCombo(host.databaseBox(), snapshot.sourceMetas, host)
        val dbBox = host.databaseBox()
        dbBox.selectedIndex = -1
        if (dbBox.itemCount > 0) {
            dbBox.selectedIndex = 0
        }
    }

    private fun setLoading(host: DataSourceViewHost, loading: Boolean) {
        host.isDataSourceLoading = loading
        host.setControlsEnabled(!loading)
        val dbBox = host.databaseBox()
        if (loading) {
            host.currMeta = null
            host.getDatabaseDriverInfoMap().clear()
            host.getDriverInfoMap().clear()
            host.getDataSourceMetaMap().clear()
            host.databaseTypeBox().model = DefaultComboBoxModel()
            host.driverBox().model = DefaultComboBoxModel()
            dbBox.model = DefaultComboBoxModel(arrayOf("正在加载…"))
            for (field in arrayOf(
                host.hostField(), host.portField(), host.databaseNameField(),
                host.oidField(), host.userField(), host.passwordField()
            )) {
                field.text = ""
            }
            host.baseDataSourceCheckBox()?.isSelected = false
            host.developmentDataSourceCheckBox()?.isSelected = false
        } else if (dbBox.itemCount == 1 && "正在加载…" == dbBox.getItemAt(0)) {
            dbBox.model = DefaultComboBoxModel()
        }
    }

    private class DataSourceSnapshot(
        val driverInfos: Array<DatabaseDriverInfo>?,
        val sourceMetas: Array<DataSourceMeta>,
        val propXml: ByteArray?
    )

    @JvmStatic
    fun fillCombo(combo: JComboBox<String>, objects: Array<out Any>?, host: DataSourceViewHost) {
        if (combo === host.databaseBox()) {
            host.getDataSourceMetaMap().clear()
        } else if (combo === host.databaseTypeBox()) {
            host.getDatabaseDriverInfoMap().clear()
        } else if (combo === host.driverBox()) {
            host.getDriverInfoMap().clear()
        }
        if (objects == null) {
            combo.model = DefaultComboBoxModel()
            return
        }
        val items = Array(objects.size) { i ->
            val obj = objects[i]
            val item = Objects.toString(obj, "")
            if (combo === host.databaseBox()) {
                host.getDataSourceMetaMap()[item] = obj as DataSourceMeta
            } else if (combo === host.databaseTypeBox()) {
                host.getDatabaseDriverInfoMap()[item] = obj as DatabaseDriverInfo
            } else if (combo === host.driverBox()) {
                host.getDriverInfoMap()[item] = obj as DriverInfo
            }
            item
        }
        combo.model = DefaultComboBoxModel(items)
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun syncCurrDataSourceValue(host: DataSourceViewHost) {
        val meta = host.currMeta ?: throw BusinessException("请选择数据源")
        val connection = getConnectionSettings(host)
        meta.databaseUrl = connection.jdbcUrl
        meta.user = connection.user
        meta.password = connection.password
        meta.driverClassName = connection.driverClass
        val databaseType = host.databaseTypeBox().selectedItem as String?
        if (databaseType != substringBefore(meta.databaseType, "-")) {
            meta.databaseType = databaseType
        }
        meta.oidMark = host.oidField().text
        host.getDataSourceMetaMap()[meta.dataSourceName.orEmpty()] = meta
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun getConnectionSettings(host: DataSourceViewHost): ConnectionSettings {
        ensureDataSourceLoaded(host)
        val driver = (host.driverBox().selectedItem as? String)?.let { host.getDriverInfoMap()[it] }
        val driverClass = driver?.driverClass
        if (driver == null || driverClass == null || StringUtil.isEmptyOrSpaces(driverClass)) {
            throw BusinessException("请选择数据库驱动")
        }
        val url = resolveConnectionUrl(
            host.currMeta, driver, host.hostField().text,
            host.portField().text, host.databaseNameField().text
        )
        val homePath = host.resolveHomePath() ?: throw BusinessException("请先设置 NC Home")
        val currentMeta = host.currMeta
        return ConnectionSettings(
            homePath = homePath,
            driverClass = driverClass,
            jdbcUrl = url,
            user = host.userField().text,
            password = host.passwordField().text,
            dataSourceName = currentMeta?.dataSourceName,
            passwordDecoded = currentMeta?.isPasswordDecoded ?: true
        )
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun resolveConnectionUrl(
        meta: DataSourceMeta?,
        driver: DriverInfo,
        host: String,
        port: String,
        database: String
    ): String {
        val original: String? = if (meta != null && meta.driverClassName == driver.driverClass) {
            defaultIfBlank(meta.databaseUrl, null)
        } else {
            null
        }
        val template = defaultIfBlank(original, driver.driverUrl)
        if (template == null || StringUtil.isEmptyOrSpaces(template)) {
            throw BusinessException("数据库驱动缺少连接地址模板")
        }
        if (!ToolUtils.isJDBCUrl(template)) {
            if (original != null && ToolUtils.getODBCDBName(original) == database) {
                return original
            }
            return ToolUtils.getODBCUrl(template, database)
        }
        val originalParts: Array<String?> = ToolUtils.getJDBCInfo(template)
        if (original != null &&
            host == (originalParts[0] ?: "") &&
            port == (originalParts[1] ?: "") &&
            database == (originalParts[2] ?: "")
        ) {
            return original
        }
        if (originalParts[0] == null) {
            throw BusinessException("无法使用主机、端口和库名编辑当前 JDBC 地址")
        }
        if (ToolUtils.hasMultipleDescriptorAddresses(template)) {
            throw BusinessException("当前为多地址 Oracle 连接串，无法使用单个主机/端口字段临时修改")
        }
        return ToolUtils.getJDBCUrl(template, database, host, port)
    }

    @JvmRecord
    data class ConnectionSettings(
        val homePath: String,
        val driverClass: String,
        val jdbcUrl: String,
        val user: String,
        val password: String,
        val dataSourceName: String?,
        val passwordDecoded: Boolean
    ) {
        constructor(
            homePath: String,
            driverClass: String,
            jdbcUrl: String,
            user: String,
            password: String
        ) : this(homePath, driverClass, jdbcUrl, user, password, null, true)

        override fun toString(): String = "ConnectionSettings[driverClass=$driverClass]"
    }

    private fun findDriverType(driverClass: String?, infos: Array<DriverInfo>?): String? {
        if (driverClass != null && infos != null) {
            for (info in infos) {
                if (driverClass == info.driverClass) {
                    return info.driverType
                }
            }
        }
        return null
    }

    @JvmStatic
    fun fillDataSourceMeta(host: DataSourceViewHost) {
        val meta = host.currMeta ?: return
        val type = substringBefore(meta.databaseType, "-")
        val data = type?.let { host.getDatabaseDriverInfoMap()[it] }
        if (data != null) {
            host.databaseTypeBox().selectedItem = type
            val infos: Array<DriverInfo>? = data.database
            fillCombo(host.driverBox(), infos, host)
            host.driverBox().selectedItem = findDriverType(meta.driverClassName, infos)
        } else {
            host.databaseTypeBox().selectedIndex = -1
            fillCombo(host.driverBox(), null, host)
            if (type != null) {
                host.reportDataSourceLoadStatus(
                    MessageFormat.format("当前 NC Home 未找到数据库类型驱动定义：{0}", type), true
                )
                UapNotifications.warn(
                    host.projectContext, "未找到驱动类型",
                    MessageFormat.format("当前 NC Home 未找到数据源类型：{0}", type)
                )
            }
        }
        fillDBConnUrl(host, meta.databaseUrl)
        host.oidField().text = meta.oidMark ?: "XX"
        host.userField().text = meta.user ?: "sa"
        val effectivePassword = if (meta.isPasswordDecoded) {
            meta.password ?: ""
        } else {
            UapDataSourceCredentialStore.getSavedPassword(
                host.projectContext,
                host.resolveHomePath(),
                meta.dataSourceName
            )
        }
        host.passwordField().text = effectivePassword
        host.baseDataSourceCheckBox()?.isSelected = meta.isBase
        host.developmentDataSourceCheckBox()?.isSelected = meta.isDesign
    }

    private fun fillDBConnUrl(host: DataSourceViewHost, url: String?) {
        if (ToolUtils.isJDBCUrl(url)) {
            val jdbc: Array<String?> = ToolUtils.getJDBCInfo(url)
            host.hostField().text = jdbc[0]
            host.portField().text = jdbc[1]
            host.databaseNameField().text = jdbc[2]
        } else {
            host.hostField().text = ""
            host.portField().text = ""
            host.databaseNameField().text = if (url == null) "" else ToolUtils.getODBCDBName(url)
        }
    }

    @JvmStatic
    fun fillDBConnByInfo(host: DataSourceViewHost, driverUrl: String?) {
        if (ToolUtils.isJDBCUrl(driverUrl)) {
            val jdbc: Array<String?> = ToolUtils.getJDBCInfo(driverUrl)
            host.portField().text = jdbc[1]
        } else {
            host.portField().text = ""
        }
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun ensureDataSourceLoaded(host: DataSourceViewHost) {
        if (host.isDataSourceLoading) {
            throw BusinessException("数据源配置正在加载，请稍候")
        }
        val homePath = host.resolveHomePath()
        if (homePath == null || StringUtil.isEmptyOrSpaces(homePath)) {
            throw BusinessException("请先设置 NC Home")
        }
        if (!host.isDataSourceLoadedFor(homePath)) {
            throw BusinessException("当前 NC Home 的数据源配置尚未成功加载")
        }
    }

    private fun defaultIfBlank(str: String?, defaultStr: String?): String? =
        if (str == null || StringUtil.isEmptyOrSpaces(str)) defaultStr else str

    private fun substringBefore(str: String?, separator: String): String? {
        if (str.isNullOrEmpty()) {
            return str
        }
        val pos = str.indexOf(separator)
        return if (pos == -1) str else str.substring(0, pos)
    }
}
