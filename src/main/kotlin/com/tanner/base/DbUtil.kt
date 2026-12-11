package com.tanner.base

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressIndicator
import com.tanner.datadictionary.engine.IEngine
import com.tanner.datadictionary.engine.MySqlEngine
import com.tanner.datadictionary.engine.OracleEngine
import java.io.IOException
import java.sql.Blob
import java.sql.Clob
import java.sql.Connection
import java.sql.Driver
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.SQLFeatureNotSupportedException
import java.sql.Types
import java.util.HexFormat
import java.util.Locale
import java.util.Properties
import java.util.TreeMap
import java.util.concurrent.Executor

object DbUtil {

    const val CONNECT_TIMEOUT_SECONDS: Int = 10
    const val QUERY_TIMEOUT_SECONDS: Int = 30
    private val LOG = Logger.getInstance(DbUtil::class.java)

    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun executeQuery(
        connection: Connection,
        sql: String,
        paramList: List<Any?>?,
        indicator: ProgressIndicator? = null
    ): MutableList<MutableMap<String, Any?>> {
        checkCanceled(indicator)
        try {
            connection.prepareStatement(sql).use { preparedStatement ->
                configureQueryTimeout(preparedStatement)
                if (paramList != null) {
                    for (i in paramList.indices) {
                        checkCanceled(indicator)
                        preparedStatement.setObject(i + 1, paramList[i])
                    }
                }
                checkCanceled(indicator)
                preparedStatement.executeQuery().use { resultSet ->
                    val resultList = ArrayList<MutableMap<String, Any?>>()
                    val resultSetMetaData = resultSet.metaData
                    while (resultSet.next()) {
                        checkCanceled(indicator)
                        val map: MutableMap<String, Any?> = TreeMap(String.CASE_INSENSITIVE_ORDER)
                        for (i in 1..resultSetMetaData.columnCount) {
                            val columnName = resultSetMetaData.getColumnLabel(i)
                            val columnValue = resultSet.getObject(i)
                            map[columnName] = columnValue
                        }
                        resultList.add(map)
                    }
                    return resultList
                }
            }
        } catch (e: SQLException) {
            throw BusinessException("查询失败:" + e.message, e)
        }
    }

    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun getInsertScripts(
        connection: Connection,
        tableName: String?,
        querySql: String,
        paramList: List<Any?>?,
        spiltGo: Boolean,
        indicator: ProgressIndicator? = null
    ): MutableList<String> {
        val exportSqls = ArrayList<String>()
        val escapeBackslash = shouldEscapeBackslashForConnection(connection)
        try {
            connection.prepareStatement(querySql).use { preparedStatement ->
                checkCanceled(indicator)
                configureQueryTimeout(preparedStatement)
                if (paramList != null) {
                    for (i in paramList.indices) {
                        checkCanceled(indicator)
                        preparedStatement.setObject(i + 1, paramList[i])
                    }
                }
                preparedStatement.executeQuery().use { resultSet ->
                    val resultSetMetaData = resultSet.metaData
                    while (resultSet.next()) {
                        checkCanceled(indicator)
                        val exportSql = StringBuilder("insert into ")
                            .append(tableName).append(" ")
                        val columnNames = StringBuilder("(")
                        val columnValues = StringBuilder("(")
                        for (i in 1..resultSetMetaData.columnCount) {
                            val columnName = resultSetMetaData.getColumnLabel(i)
                            val columnType = resultSetMetaData.getColumnType(i)
                            val columnValue = resultSet.getObject(i)
                            columnNames.append(columnName).append(",")
                            columnValues.append(getColumnValue(columnType, columnValue, escapeBackslash)).append(",")
                        }
                        columnNames.deleteCharAt(columnNames.length - 1).append(")")
                        columnValues.deleteCharAt(columnValues.length - 1).append(")")
                        exportSql.append(columnNames).append(" values ").append(columnValues)
                            .append(";")
                        if (spiltGo) {
                            exportSql.append("\ngo\n")
                        }
                        exportSqls.add(exportSql.toString())
                    }
                }
            }
            return exportSqls
        } catch (e: SQLException) {
            throw BusinessException("查询失败:" + e.message, e)
        } catch (e: IllegalArgumentException) {
            throw BusinessException("生成插入脚本失败:" + e.message, e)
        }
    }

    private fun checkCanceled(indicator: ProgressIndicator?) {
        indicator?.checkCanceled()
    }

    @JvmStatic
    @JvmOverloads
    fun getColumnValue(columnType: Int, columnValue: Any?, escapeBackslash: Boolean = false): String {
        if (columnValue == null) {
            return "NULL"
        }
        return when (columnType) {
            Types.VARCHAR, Types.CHAR, Types.LONGVARCHAR,
            Types.NVARCHAR, Types.NCHAR, Types.LONGNVARCHAR,
            Types.DATE, Types.TIME, Types.TIMESTAMP,
            Types.TIME_WITH_TIMEZONE, Types.TIMESTAMP_WITH_TIMEZONE ->
                quoteSqlValue(columnValue.toString(), escapeBackslash)

            Types.CLOB, Types.NCLOB -> quoteSqlValue(readTextValue(columnValue), escapeBackslash)
            Types.BOOLEAN, Types.BIT ->
                if (columnValue is Boolean) (if (columnValue) "1" else "0")
                else columnValue.toString()

            Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB ->
                "X'" + HexFormat.of().formatHex(readBinaryValue(columnValue)) + "'"

            else -> columnValue.toString()
        }
    }

    private fun readTextValue(value: Any): String {
        if (value !is Clob) {
            return value.toString()
        }
        try {
            value.characterStream.use { reader ->
                val content = StringBuilder()
                val buffer = CharArray(4096)
                var length = reader.read(buffer)
                while (length != -1) {
                    content.appendRange(buffer, 0, length)
                    length = reader.read(buffer)
                }
                return content.toString()
            }
        } catch (e: SQLException) {
            throw IllegalArgumentException("读取 CLOB 字段失败", e)
        } catch (e: IOException) {
            throw IllegalArgumentException("读取 CLOB 字段失败", e)
        }
    }

    private fun readBinaryValue(value: Any): ByteArray {
        if (value is ByteArray) {
            return value
        }
        if (value is Blob) {
            try {
                value.binaryStream.use { input ->
                    return input.readAllBytes()
                }
            } catch (e: SQLException) {
                throw IllegalArgumentException("读取 BLOB 字段失败", e)
            } catch (e: IOException) {
                throw IllegalArgumentException("读取 BLOB 字段失败", e)
            }
        }
        throw IllegalArgumentException(
            "不支持的二进制字段类型: " + value.javaClass.name
        )
    }

    @JvmStatic
    @JvmOverloads
    fun quoteSqlValue(value: String, escapeBackslash: Boolean = false): String {
        if (!escapeBackslash) {
            return "'" + value.replace("'", "''") + "'"
        }
        val sb = StringBuilder(value.length + 16)
        sb.append('\'')
        for (ch in value) {
            when (ch) {
                '\'' -> sb.append("''")
                '\\' -> sb.append("\\\\")
                '\u0000' -> sb.append("\\0")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\u001a' -> sb.append("\\Z")
                else -> sb.append(ch)
            }
        }
        sb.append('\'')
        return sb.toString()
    }

    /**
     * Determines whether MySQL / OceanBase backslash literal escaping is active on [connection].
     * In MySQL (and OceanBase MySQL mode), backslash is an escape character inside string literals unless
     * `NO_BACKSLASH_ESCAPES` is enabled in `@@sql_mode`. Oracle always uses standard SQL `''`-only literals.
     */
    @JvmStatic
    fun shouldEscapeBackslashForConnection(connection: Connection): Boolean {
        val productName = runCatching {
            connection.metaData?.databaseProductName?.lowercase(Locale.getDefault())
        }.getOrNull().orEmpty()
        if (!productName.contains("mysql") && !productName.contains("oceanbase")) {
            return false
        }
        val sqlMode = runCatching {
            connection.prepareStatement("SELECT @@SESSION.sql_mode").use { ps ->
                configureQueryTimeout(ps)
                ps.executeQuery().use { rs ->
                    if (rs.next()) rs.getObject(1)?.toString() else null
                }
            }
        }.getOrNull()?.uppercase(Locale.getDefault()) ?: return true
        return !sqlMode.split(',').any { it.trim() == "NO_BACKSLASH_ESCAPES" }
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun getEngine(connection: Connection): IEngine {
        val databaseProductName: String?
        try {
            val metaData = connection.metaData
            databaseProductName = metaData.databaseProductName
        } catch (e: SQLException) {
            throw BusinessException("读取数据库类型失败: " + e.message, e)
        }
        val normalizedName = databaseProductName?.lowercase(Locale.getDefault()) ?: ""
        if (normalizedName.contains("oracle")) {
            return OracleEngine()
        }
        if (normalizedName.contains("mysql") || normalizedName.contains("oceanbase")) {
            return MySqlEngine()
        }
        throw BusinessException("不支持此数据库类型:$databaseProductName")
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun getConnection(
        classLoader: ClassLoader,
        driverClass: String?,
        jdbcUrl: String?,
        userName: String?,
        pwd: String?
    ): Connection {
        val connection: Connection?
        try {
            val driverClazz = classLoader.loadClass(driverClass)
            val deiver = driverClazz.getConstructor().newInstance() as Driver
            val properties = Properties()
            properties["user"] = userName
            properties["password"] = pwd
            properties["connectTimeout"] = (CONNECT_TIMEOUT_SECONDS * 1000).toString()
            properties["socketTimeout"] = (QUERY_TIMEOUT_SECONDS * 1000).toString()
            properties["oracle.net.CONNECT_TIMEOUT"] = (CONNECT_TIMEOUT_SECONDS * 1000).toString()
            properties["oracle.jdbc.ReadTimeout"] = (QUERY_TIMEOUT_SECONDS * 1000).toString()
            connection = deiver.connect(jdbcUrl, properties)
        } catch (e: Exception) {
            throw BusinessException("获取数据库连接失败!" + e.message, e)
        }
        if (connection == null) {
            throw BusinessException("获取数据库连接失败!")
        }
        configureNetworkTimeout(connection)
        return connection
    }

    @Throws(SQLException::class)
    private fun configureQueryTimeout(statement: PreparedStatement) {
        try {
            statement.queryTimeout = QUERY_TIMEOUT_SECONDS
        } catch (exception: SQLFeatureNotSupportedException) {
            LOG.debug("JDBC 驱动不支持查询超时", exception)
        }
    }

    private fun configureNetworkTimeout(connection: Connection) {
        try {
            connection.setNetworkTimeout(Executor { it.run() }, QUERY_TIMEOUT_SECONDS * 1000)
        } catch (exception: SQLException) {
            LOG.debug("JDBC 驱动不支持网络读取超时", exception)
        } catch (exception: UnsupportedOperationException) {
            LOG.debug("JDBC 驱动不支持网络读取超时", exception)
        }
    }

    @JvmStatic
    fun closeResource(
        connection: Connection?,
        preparedStatement: PreparedStatement?,
        resultSet: ResultSet?
    ) {
        if (resultSet != null) {
            try {
                resultSet.close()
            } catch (exception: SQLException) {
                LOG.warn("关闭 JDBC ResultSet 失败", exception)
            }
        }
        if (preparedStatement != null) {
            try {
                preparedStatement.close()
            } catch (exception: SQLException) {
                LOG.warn("关闭 JDBC PreparedStatement 失败", exception)
            }
        }
        if (connection != null) {
            try {
                connection.close()
            } catch (exception: SQLException) {
                LOG.warn("关闭 JDBC Connection 失败", exception)
            }
        }
    }
}
