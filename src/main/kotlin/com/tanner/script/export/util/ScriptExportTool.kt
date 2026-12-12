package com.tanner.script.export.util

import com.intellij.openapi.progress.ProgressIndicator
import com.tanner.base.ClassLoaderUtil
import com.tanner.base.DbUtil
import com.tanner.base.SafeYamlCodec
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.sql.Connection
import java.util.Collections


class ScriptExportTool() {

    private var driverClass: String? = null
    private var jdbcUrl: String? = null
    private var userName: String? = null
    private var pwd: String? = null
    private var homePath: String? = null
    private var exportMode = 0
    private var spiltGo = false
    private var connection: Connection? = null
    private var progressIndicator: ProgressIndicator? = null

    constructor(
        homePath: String?, driverClass: String?, jdbcUrl: String?, userName: String?,
        pwd: String?, exportMode: Int, spiltGo: Boolean
    ) : this() {
        this.homePath = homePath
        this.driverClass = driverClass
        this.jdbcUrl = jdbcUrl
        this.userName = userName
        this.pwd = pwd
        this.exportMode = exportMode
        this.spiltGo = spiltGo
    }

    private val written = linkedSetOf<File>()

    @JvmOverloads
    @Throws(Exception::class)
    fun export(
        exportPath: String, heavyNodeCode: String?, lightNodeCode: String?, mdName: String?,
        mdModule: String?, indicator: ProgressIndicator? = null
    ): List<File> {
        written.clear()
        this.progressIndicator = indicator
        try {
            ClassLoaderUtil.getUapJdbcClassLoader(homePath).use { classLoader ->
                DbUtil.getConnection(classLoader, driverClass, jdbcUrl, userName, pwd).use { openedConnection ->
                    this.connection = openedConnection
                    checkCanceled()
                    exportHeavyNodeCode(exportPath, heavyNodeCode)
                    checkCanceled()
                    exportLightNodeCode(exportPath, lightNodeCode)
                    checkCanceled()
                    exportMdName(exportPath, mdName)
                    checkCanceled()
                    exportMdModule(exportPath, mdModule)
                }
            }
        } finally {
            connection = null
            progressIndicator = null
        }
        return written.toList()
    }

    /**
     * Connection opened by [export]; only valid while an export is running.
     */
    private val activeConnection: Connection
        get() = checkNotNull(connection)

    private fun getExportSqls(configList: List<Map<String, String>>, parma: String): List<String> {
        return buildExportSqls(
            conn = activeConnection,
            configList = configList,
            parma = parma,
            exportMode = exportMode,
            splitGo = spiltGo,
            indicator = progressIndicator
        )
    }

    private fun getAllHeavyNodeCodeByParent(heavyNodeCode: String): List<Any> {
        val heavyCodes = LinkedHashSet<Any>()
        if (isModuleId(heavyNodeCode)) {
            for (moduleId in getDescendantModuleIds(heavyNodeCode)) {
                checkCanceled()
                val rows = DbUtil.executeQuery(
                    activeConnection,
                    "select FUNCODE from SM_FUNCREGISTER where OWN_MODULE = ?",
                    listOf<Any>(moduleId)
                )
                rows.forEach { row -> addValue(row, "FUNCODE", heavyCodes) }
            }
        } else {
            collectNodeCodes(
                "SM_FUNCREGISTER", "FUNCODE", "CFUNID", "PARENT_ID",
                heavyNodeCode, heavyCodes
            )
        }
        return ArrayList(heavyCodes)
    }

    private fun getDescendantModuleIds(rootModuleId: String): List<String> {
        val moduleIds = LinkedHashSet<String>()
        val pending = ArrayDeque<String>()
        pending.add(rootModuleId)
        while (pending.isNotEmpty()) {
            checkCanceled()
            val moduleId = pending.removeFirst()
            if (!moduleIds.add(moduleId)) {
                continue
            }
            val rows = DbUtil.executeQuery(
                activeConnection,
                "select MODULEID from DAP_DAPSYSTEM where PARENTCODE = ?",
                listOf<Any>(moduleId)
            )
            for (row in rows) {
                val child = row["MODULEID"]?.toString() ?: ""
                if (child.isNotBlank() && !moduleIds.contains(child)) {
                    pending.addLast(child)
                }
            }
        }
        return ArrayList(moduleIds)
    }

    private fun collectNodeCodes(
        tableName: String, codeColumn: String, idColumn: String,
        parentColumn: String, rootCode: String,
        codes: LinkedHashSet<Any>
    ) {
        checkCanceled()
        val roots = DbUtil.executeQuery(
            activeConnection,
            "select " + idColumn + "," + codeColumn + " from " + tableName
                    + " where " + codeColumn + " = ?",
            listOf<Any>(rootCode)
        )
        val pending = ArrayDeque<String>()
        val visited = LinkedHashSet<String>()
        for (root in roots) {
            addValue(root, codeColumn, codes)
            val rootId = root[idColumn]?.toString() ?: ""
            if (rootId.isNotBlank()) {
                pending.add(rootId)
            }
        }
        while (pending.isNotEmpty()) {
            checkCanceled()
            val parentId = pending.removeFirst()
            if (!visited.add(parentId)) {
                continue
            }
            val children = DbUtil.executeQuery(
                activeConnection,
                "select " + idColumn + "," + codeColumn + " from " + tableName
                        + " where " + parentColumn + " = ? order by " + codeColumn,
                listOf<Any>(parentId)
            )
            for (child in children) {
                addValue(child, codeColumn, codes)
                val childId = child[idColumn]?.toString() ?: ""
                if (childId.isNotBlank() && !visited.contains(childId)) {
                    pending.addLast(childId)
                }
            }
        }
    }

    private fun addValue(row: Map<String, Any?>, key: String, values: MutableSet<Any>) {
        val value = row[key]
        if (value != null) {
            values.add(value)
        }
    }

    private fun readExportConfig(yamlName: String): List<Map<String, String>> {
        val yamlPath = "../../../../../config/$yamlName"
        return javaClass.getResourceAsStream(yamlPath).use { resourceAsStream ->
            if (resourceAsStream == null) {
                throw IllegalArgumentException("找不到导出配置: $yamlName")
            }
            val loaded = SafeYamlCodec.load(resourceAsStream)
            val rows = loaded as? List<*>
                ?: throw IllegalArgumentException("导出配置根节点必须是列表: $yamlName")
            val result = ArrayList<Map<String, String>>(rows.size)
            for (row in rows) {
                val values = row as? Map<*, *>
                    ?: throw IllegalArgumentException("导出配置项必须是映射: $yamlName")
                val converted = LinkedHashMap<String, String>()
                for ((key, value) in values.entries) {
                    if (key !is String || value !is String) {
                        throw IllegalArgumentException(
                            "导出配置键和值必须是字符串: $yamlName"
                        )
                    }
                    converted[key] = value
                }
                result.add(converted)
            }
            result
        }
    }

    private fun exportHeavyNodeCode(exportPath: String, heavyNodeCode: String?) {
        if (heavyNodeCode.isNullOrEmpty()) {
            return
        }
        val scriptDirectory = File(exportPath, "heavyNodeCode")
        if (!scriptDirectory.exists()) {
            scriptDirectory.mkdirs()
        }
        val configList = readExportConfig("heavyNodeCode.yaml")
        val allHeavyNodeCodeByParent = getAllHeavyNodeCodeByParent(heavyNodeCode)
        for (nodeCode in allHeavyNodeCodeByParent) {
            checkCanceled()
            val scriptFile = resolveSqlFile(scriptDirectory, nodeCode.toString())
            scriptFile.createNewFile()
            writeSqlLines(scriptFile, getExportSqls(configList, nodeCode.toString()))
        }
    }

    private fun getAllLightNodeCodeByParent(lightNodeCode: String): List<Any> {
        val lightCodes = LinkedHashSet<Any>()
        if (isModuleId(lightNodeCode)) {
            for (moduleId in getDescendantModuleIds(lightNodeCode)) {
                checkCanceled()
                val rows = DbUtil.executeQuery(
                    activeConnection,
                    "select CODE from SM_APPREGISTER where OWN_MODULE = ?",
                    listOf<Any>(moduleId)
                )
                rows.forEach { row -> addValue(row, "CODE", lightCodes) }
            }
        } else {
            collectNodeCodes(
                "SM_APPREGISTER", "CODE", "PK_APPREGISTER", "PARENT_ID",
                lightNodeCode, lightCodes
            )
        }
        return ArrayList(lightCodes)
    }

    private fun isModuleId(code: String): Boolean {
        val sql = "select 1 from DAP_DAPSYSTEM where MODULEID = ?"
        val list = DbUtil.executeQuery(activeConnection, sql, listOf<Any>(code))
        return list.isNotEmpty()
    }

    private fun exportLightNodeCode(exportPath: String, lightNodeCode: String?) {
        if (lightNodeCode.isNullOrEmpty()) {
            return
        }
        val scriptDirectory = File(exportPath, "lightNodeCode")
        if (!scriptDirectory.exists()) {
            scriptDirectory.mkdirs()
        }
        val configList = readExportConfig(LIGHT_NODE_CONFIG_FILE)
        val allLightNodeCodeByParent = getAllLightNodeCodeByParent(lightNodeCode)
        for (nodeCode in allLightNodeCodeByParent) {
            checkCanceled()
            val scriptFile = resolveSqlFile(scriptDirectory, nodeCode.toString())
            scriptFile.createNewFile()
            writeSqlLines(scriptFile, getExportSqls(configList, nodeCode.toString()))
        }
    }

    private fun exportMdName(exportPath: String, mdName: String?) {
        if (mdName.isNullOrEmpty()) {
            return
        }
        val scriptDirectory = File(exportPath, "mdName")
        if (!scriptDirectory.exists()) {
            scriptDirectory.mkdirs()
        }
        val configList = readExportConfig("mdName.yaml")
        val scriptFile = resolveSqlFile(scriptDirectory, mdName)
        scriptFile.createNewFile()
        writeSqlLines(scriptFile, getExportSqls(configList, mdName))
    }

    private fun exportMdModule(exportPath: String, mdModule: String?) {
        if (mdModule.isNullOrEmpty()) {
            return
        }
        val scriptDirectory = File(exportPath, "mdModule")
        if (!scriptDirectory.exists()) {
            scriptDirectory.mkdirs()
        }
        val configList = readExportConfig("mdModule.yaml")
        val scriptFile = resolveSqlFile(scriptDirectory, mdModule)
        scriptFile.createNewFile()
        writeSqlLines(scriptFile, getExportSqls(configList, mdModule))
    }

    private fun checkCanceled() {
        progressIndicator?.checkCanceled()
    }

    private fun resolveSqlFile(directory: File, name: String): File {
        if (name.isBlank() || !name.matches(SQL_FILE_NAME_PATTERN)
            || "." == name || ".." == name
        ) {
            throw IllegalArgumentException("非法导出文件名: $name")
        }
        val directoryPath = directory.toPath().toAbsolutePath().normalize()
        val filePath = directoryPath.resolve("$name.sql").normalize()
        if (filePath.parent != directoryPath) {
            throw IllegalArgumentException("非法导出文件名: $name")
        }
        return filePath.toFile()
    }

    private fun writeSqlLines(file: File, lines: List<String>) {
        val content = if (lines.isEmpty()) "" else lines.joinToString(System.lineSeparator()) + System.lineSeparator()
        Files.writeString(file.toPath(), content, StandardCharsets.UTF_8)
        written.add(file)
    }

    companion object {

        private const val EXPORTMODE_DELETE_THEN_INSERT = 0
        private const val EXPORTMODE_INSERT = 1
        private const val EXPORTMODE_DELETE = 2
        private const val LIGHT_NODE_CONFIG_FILE = "lightNodeCode_ncc2005.yaml"
        private val SQL_FILE_NAME_PATTERN = Regex("[\\p{L}\\p{N}._-]+")

        @JvmStatic
        fun resolveTemplateReuseGuard(tableName: String?): DbUtil.InsertNotExistsGuard? {
            return when (tableName?.trim()?.lowercase()) {
                "pub_billtemplet_b", "pub_billtemplet_t", "pub_billtemplet" ->
                    DbUtil.InsertNotExistsGuard("pub_billtemplet", "pk_billtemplet", "pk_billtemplet")
                "pub_query_condition" ->
                    DbUtil.InsertNotExistsGuard("pub_query_templet", "id", "pk_templet")
                "pub_query_templet" ->
                    DbUtil.InsertNotExistsGuard("pub_query_templet", "id", "id")
                else -> null
            }
        }

        @JvmStatic
        @JvmOverloads
        @Throws(Exception::class)
        fun buildExportSqls(
            conn: Connection,
            configList: List<Map<String, String>>,
            parma: String,
            exportMode: Int,
            splitGo: Boolean,
            indicator: ProgressIndicator? = null
        ): List<String> {
            val exportSqls = ArrayList<String>()
            when (exportMode) {
                EXPORTMODE_DELETE_THEN_INSERT -> {
                    // Never widen DELETE to clobber shared templates owned/referenced by other nodes;
                    // instead reuse existing target shared templates (master + child tables) via WHERE NOT EXISTS!
                    exportSqls.addAll(
                        buildDeleteSqlsForConfig(
                            configList = configList,
                            parameter = parma,
                            splitGo = splitGo,
                            protectSharedTemplates = true
                        )
                    )
                    exportSqls.addAll(
                        buildInsertSqlsForConfig(
                            conn = conn,
                            configList = configList,
                            parma = parma,
                            splitGo = splitGo,
                            indicator = indicator,
                            guardSharedTemplates = true
                        )
                    )
                }

                EXPORTMODE_INSERT -> exportSqls.addAll(
                    buildInsertSqlsForConfig(
                        conn = conn,
                        configList = configList,
                        parma = parma,
                        splitGo = splitGo,
                        indicator = indicator,
                        guardSharedTemplates = false
                    )
                )

                EXPORTMODE_DELETE -> exportSqls.addAll(
                    buildDeleteSqlsForConfig(
                        configList = configList,
                        parameter = parma,
                        splitGo = splitGo,
                        protectSharedTemplates = true
                    )
                )

                else -> {}
            }
            return exportSqls
        }

        @JvmStatic
        @JvmOverloads
        @Throws(Exception::class)
        fun buildInsertSqlsForConfig(
            conn: Connection,
            configList: List<Map<String, String>>,
            parma: String,
            splitGo: Boolean,
            indicator: ProgressIndicator? = null,
            guardSharedTemplates: Boolean = false
        ): List<String> {
            val generatedInserts = ArrayList<String>()
            val billTemplatePkLiterals = LinkedHashSet<String>()
            val queryTemplatePkLiterals = LinkedHashSet<String>()
            for (stringStringMap in configList) {
                indicator?.checkCanceled()
                val tableName = stringStringMap["tableName"]
                val querySql = checkNotNull(stringStringMap["sql"])
                val count = countSqlPlaceholders(querySql)
                val paramList = ArrayList<Any>(Collections.nCopies(count, parma))
                val guard = if (guardSharedTemplates && !stringStringMap["deleteOnlySql"].isNullOrBlank()) {
                    resolveTemplateReuseGuard(tableName)
                } else {
                    null
                }
                val pkCollector = when (guard?.targetTable) {
                    "pub_billtemplet" -> billTemplatePkLiterals
                    "pub_query_templet" -> queryTemplatePkLiterals
                    else -> null
                }
                generatedInserts.addAll(
                    DbUtil.getInsertScripts(
                        conn, tableName, querySql, paramList,
                        splitGo, indicator, guard, pkCollector
                    )
                )
            }
            if (!guardSharedTemplates || (billTemplatePkLiterals.isEmpty() && queryTemplatePkLiterals.isEmpty())) {
                return generatedInserts
            }
            // Purge logically deleted (dr = 1) tombstones matching exported template PKs before guarded INSERTs
            // so target assignments never dangle to a dr=1 master with missing child rows, while active (dr=0/null)
            // shared templates owned by other nodes remain completely untouched.
            val suffix = if (splitGo) "\ngo\n" else ""
            val exportSqls = ArrayList<String>(
                billTemplatePkLiterals.size * 3 + queryTemplatePkLiterals.size * 2 + generatedInserts.size
            )
            for (pkLit in billTemplatePkLiterals) {
                exportSqls.add(
                    "delete from pub_billtemplet_b where pk_billtemplet = $pkLit and exists " +
                        "(select 1 from pub_billtemplet where pk_billtemplet = $pkLit and dr = 1);$suffix"
                )
                exportSqls.add(
                    "delete from pub_billtemplet_t where pk_billtemplet = $pkLit and exists " +
                        "(select 1 from pub_billtemplet where pk_billtemplet = $pkLit and dr = 1);$suffix"
                )
                exportSqls.add("delete from pub_billtemplet where pk_billtemplet = $pkLit and dr = 1;$suffix")
            }
            for (pkLit in queryTemplatePkLiterals) {
                exportSqls.add(
                    "delete from pub_query_condition where pk_templet = $pkLit and exists " +
                        "(select 1 from pub_query_templet where id = $pkLit and dr = 1);$suffix"
                )
                exportSqls.add("delete from pub_query_templet where id = $pkLit and dr = 1;$suffix")
            }
            exportSqls.addAll(generatedInserts)
            return exportSqls
        }

        @JvmStatic
        @JvmOverloads
        @Throws(Exception::class)
        fun buildDeleteSqlsForConfig(
            configList: List<Map<String, String>>,
            parameter: String,
            splitGo: Boolean,
            protectSharedTemplates: Boolean = true
        ): List<String> {
            val result = ArrayList<String>(configList.size)
            for (entry in configList) {
                result.add(
                    buildSingleDeleteStatement(
                        entry = entry,
                        parameter = parameter,
                        splitGo = splitGo,
                        protectSharedTemplates = protectSharedTemplates
                    )
                )
            }
            return result
        }

        private fun buildSingleDeleteStatement(
            entry: Map<String, String>,
            parameter: String,
            splitGo: Boolean,
            protectSharedTemplates: Boolean
        ): String {
            val baseSql = entry["sql"]
            val deleteOnlySql = entry["deleteOnlySql"]
            if (!protectSharedTemplates || deleteOnlySql.isNullOrBlank()) {
                return buildDeleteStatement(baseSql, parameter, splitGo)
            }
            return buildDeleteStatement(deleteOnlySql, parameter, splitGo)
        }

        @JvmStatic
        @Throws(Exception::class)
        fun buildDeleteStatement(querySql: String?, parameter: String?, splitGo: Boolean): String {
            if (querySql == null || querySql.isBlank()) {
                throw IllegalArgumentException("导出配置中的 SQL 不能为空")
            }
            val fromIndex = findSqlKeyword(querySql, "from")
            if (fromIndex < 0) {
                throw IllegalArgumentException("导出配置 SQL 缺少 FROM: $querySql")
            }
            val escapedParameter = "'" + (parameter ?: "").replace("'", "''") + "'"
            val deleteSql = "delete " + replaceSqlPlaceholders(
                querySql.substring(fromIndex), escapedParameter
            ) + ";"
            return if (splitGo) deleteSql + "\ngo\n" else deleteSql
        }

        private fun replaceSqlPlaceholders(sql: String, replacement: String): String {
            val result = StringBuilder(sql.length)
            var inSingleQuote = false
            var inDoubleQuote = false
            var i = 0
            while (i < sql.length) {
                val current = sql[i]
                if (current == '\'' && !inDoubleQuote) {
                    result.append(current)
                    if (inSingleQuote && i + 1 < sql.length && sql[i + 1] == '\'') {
                        i++
                        result.append(sql[i])
                    } else {
                        inSingleQuote = !inSingleQuote
                    }
                } else if (current == '"' && !inSingleQuote) {
                    result.append(current)
                    inDoubleQuote = !inDoubleQuote
                } else if (current == '?' && !inSingleQuote && !inDoubleQuote) {
                    result.append(replacement)
                } else {
                    result.append(current)
                }
                i++
            }
            return result.toString()
        }

        private fun findSqlKeyword(sql: String, keyword: String): Int {
            val normalizedKeyword = keyword.lowercase()
            var inSingleQuote = false
            var inDoubleQuote = false
            var i = 0
            while (i <= sql.length - keyword.length) {
                val current = sql[i]
                if (current == '\'' && !inDoubleQuote) {
                    if (inSingleQuote && i + 1 < sql.length && sql[i + 1] == '\'') {
                        i++
                    } else {
                        inSingleQuote = !inSingleQuote
                    }
                } else if (current == '"' && !inSingleQuote) {
                    inDoubleQuote = !inDoubleQuote
                } else if (!inSingleQuote && !inDoubleQuote) {
                    val end = i + keyword.length
                    val startsAtBoundary = i == 0 || !Character.isJavaIdentifierPart(sql[i - 1])
                    val endsAtBoundary = end == sql.length
                            || !Character.isJavaIdentifierPart(sql[end])
                    if (startsAtBoundary && endsAtBoundary
                        && sql.substring(i, end).lowercase() == normalizedKeyword
                    ) {
                        return i
                    }
                }
                i++
            }
            return -1
        }

        @JvmStatic
        fun countSqlPlaceholders(sql: String): Int {
            var count = 0
            var inSingleQuote = false
            var inDoubleQuote = false
            var i = 0
            while (i < sql.length) {
                val current = sql[i]
                if (current == '\'' && !inDoubleQuote) {
                    if (inSingleQuote && i + 1 < sql.length && sql[i + 1] == '\'') {
                        i++
                    } else {
                        inSingleQuote = !inSingleQuote
                    }
                } else if (current == '"' && !inSingleQuote) {
                    inDoubleQuote = !inDoubleQuote
                } else if (current == '?' && !inSingleQuote && !inDoubleQuote) {
                    count++
                }
                i++
            }
            return count
        }
    }

}
