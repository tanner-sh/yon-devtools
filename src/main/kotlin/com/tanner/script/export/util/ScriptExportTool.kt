package com.tanner.script.export.util

import com.intellij.openapi.progress.ProgressIndicator
import com.tanner.base.ClassLoaderUtil
import com.tanner.base.DbUtil
import com.tanner.base.SafeYamlCodec
import com.tanner.base.UapUtil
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

    @JvmOverloads
    @Throws(Exception::class)
    fun export(
        exportPath: String, heavyNodeCode: String?, lightNodeCode: String?, mdName: String?,
        mdModule: String?, indicator: ProgressIndicator? = null
    ) {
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
    }

    /**
     * Connection opened by [export]; only valid while an export is running.
     */
    private val activeConnection: Connection
        get() = checkNotNull(connection)

    private fun getExportSqls(configList: List<Map<String, String>>, parma: String): List<String> {
        val exportSqls = ArrayList<String>()
        when (exportMode) {
            EXPORTMODE_DELETE_THEN_INSERT -> {
                val reinsertBillIds = queryExportedTemplateIds(configList, "pub_billtemplet", "pk_billtemplet", parma)
                val reinsertQueryIds = queryExportedTemplateIds(configList, "pub_query_templet", "id", parma)
                exportSqls.addAll(
                    buildDeleteSqls(
                        configList = configList,
                        parma = parma,
                        protectSharedTemplates = true,
                        reinsertBillTemplateIds = reinsertBillIds,
                        reinsertQueryTemplateIds = reinsertQueryIds
                    )
                )
                exportSqls.addAll(buildInsertSqls(configList, parma))
            }

            EXPORTMODE_INSERT -> exportSqls.addAll(buildInsertSqls(configList, parma))
            EXPORTMODE_DELETE -> exportSqls.addAll(buildDeleteSqls(configList, parma, protectSharedTemplates = true))
            else -> {}
        }
        return exportSqls
    }

    private fun queryExportedTemplateIds(
        configList: List<Map<String, String>>,
        tableName: String,
        idColumn: String,
        parma: String
    ): Set<String> {
        val conn = connection ?: return emptySet()
        val entry = configList.firstOrNull { it["tableName"].equals(tableName, ignoreCase = true) } ?: return emptySet()
        val querySql = entry["sql"] ?: return emptySet()
        val count = countSqlPlaceholders(querySql)
        val paramList = ArrayList<Any>(Collections.nCopies(count, parma))
        return runCatching {
            val rows = DbUtil.executeQuery(conn, querySql, paramList)
            val ids = LinkedHashSet<String>()
            for (row in rows) {
                val matchedVal = row.entries.firstOrNull { it.key.equals(idColumn, ignoreCase = true) }?.value
                val text = matchedVal?.toString()?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    ids.add(text)
                }
            }
            ids
        }.getOrDefault(emptySet())
    }

    private fun buildDeleteSqls(
        configList: List<Map<String, String>>,
        parma: String,
        protectSharedTemplates: Boolean = true,
        reinsertBillTemplateIds: Set<String> = emptySet(),
        reinsertQueryTemplateIds: Set<String> = emptySet()
    ): List<String> {
        val exportSqls = ArrayList<String>()
        for (stringStringMap in configList) {
            checkCanceled()
            exportSqls.add(
                buildSingleDeleteStatement(
                    entry = stringStringMap,
                    parameter = parma,
                    splitGo = spiltGo,
                    protectSharedTemplates = protectSharedTemplates,
                    reinsertBillTemplateIds = reinsertBillTemplateIds,
                    reinsertQueryTemplateIds = reinsertQueryTemplateIds
                )
            )
        }
        return exportSqls
    }

    private fun buildInsertSqls(configList: List<Map<String, String>>, parma: String): List<String> {
        val exportSqls = ArrayList<String>()
        for (stringStringMap in configList) {
            checkCanceled()
            val tableName = stringStringMap["tableName"]
            val querySql = checkNotNull(stringStringMap["sql"])
            val count = countSqlPlaceholders(querySql)
            val paramList = ArrayList<Any>(Collections.nCopies(count, parma))
            exportSqls.addAll(
                DbUtil.getInsertScripts(
                    activeConnection, tableName, querySql, paramList,
                    spiltGo, progressIndicator
                )
            )
        }
        return exportSqls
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
        val version = UapUtil.getUapVersion(homePath)
        val configList = readExportConfig(selectLightNodeConfig(version))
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
    }

    companion object {

        private const val EXPORTMODE_DELETE_THEN_INSERT = 0
        private const val EXPORTMODE_INSERT = 1
        private const val EXPORTMODE_DELETE = 2
        private val SQL_FILE_NAME_PATTERN = Regex("[\\p{L}\\p{N}._-]+")
        private val NON_DIGIT_PATTERN = Regex("\\D")

        @JvmStatic
        @JvmOverloads
        @Throws(Exception::class)
        fun buildDeleteSqlsForConfig(
            configList: List<Map<String, String>>,
            parameter: String,
            splitGo: Boolean,
            protectSharedTemplates: Boolean = true,
            reinsertBillTemplateIds: Set<String> = emptySet(),
            reinsertQueryTemplateIds: Set<String> = emptySet()
        ): List<String> {
            val result = ArrayList<String>(configList.size)
            for (entry in configList) {
                result.add(
                    buildSingleDeleteStatement(
                        entry = entry,
                        parameter = parameter,
                        splitGo = splitGo,
                        protectSharedTemplates = protectSharedTemplates,
                        reinsertBillTemplateIds = reinsertBillTemplateIds,
                        reinsertQueryTemplateIds = reinsertQueryTemplateIds
                    )
                )
            }
            return result
        }

        private fun buildSingleDeleteStatement(
            entry: Map<String, String>,
            parameter: String,
            splitGo: Boolean,
            protectSharedTemplates: Boolean,
            reinsertBillTemplateIds: Set<String>,
            reinsertQueryTemplateIds: Set<String>
        ): String {
            val tableName = entry["tableName"].orEmpty().lowercase()
            val baseSql = entry["sql"]
            val deleteOnlySql = entry["deleteOnlySql"]
            if (!protectSharedTemplates || deleteOnlySql.isNullOrBlank()) {
                return buildDeleteStatement(baseSql, parameter, splitGo)
            }
            val reinsertIds = when (tableName) {
                "pub_billtemplet_b", "pub_billtemplet_t", "pub_billtemplet" -> reinsertBillTemplateIds
                "pub_query_condition", "pub_query_templet" -> reinsertQueryTemplateIds
                else -> emptySet()
            }
            if (reinsertIds.isEmpty()) {
                return buildDeleteStatement(deleteOnlySql, parameter, splitGo)
            }
            // When DELETE_THEN_INSERT WILL re-insert specific template IDs, allow deleting those exact IDs
            // so re-insertion never hits duplicate PK while STILL preserving every other shared template!
            val idColumn = when (tableName) {
                "pub_billtemplet_b", "pub_billtemplet_t", "pub_billtemplet" -> "pk_billtemplet"
                "pub_query_condition" -> "pk_templet"
                "pub_query_templet" -> "id"
                else -> return buildDeleteStatement(deleteOnlySql, parameter, splitGo)
            }
            val marker = " and $idColumn not in ("
            val markerIdx = deleteOnlySql.lowercase().lastIndexOf(marker)
            if (markerIdx < 0) {
                return buildDeleteStatement(deleteOnlySql, parameter, splitGo)
            }
            val inLiterals = reinsertIds.joinToString(", ") { "'" + it.replace("'", "''") + "'" }
            val prefix = deleteOnlySql.substring(0, markerIdx)
            val guardClause = deleteOnlySql.substring(markerIdx + " and ".length)
            val combinedSql = "$prefix and ($guardClause or $idColumn in ($inLiterals))"
            return buildDeleteStatement(combinedSql, parameter, splitGo)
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
        fun selectLightNodeConfig(version: String?): String {
            if (version != null && version.startsWith("ncc")) {
                val digits = version.substring(3).replace(NON_DIGIT_PATTERN, "")
                if (digits.length >= 4) {
                    try {
                        if (digits.substring(0, 4).toInt() >= 2005) {
                            return "lightNodeCode_ncc2005.yaml"
                        }
                    } catch (ignored: NumberFormatException) {
                        // Use the compatible generic configuration.
                    }
                }
            }
            return "lightNodeCode.yaml"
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
