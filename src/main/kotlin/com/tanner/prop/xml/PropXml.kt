package com.tanner.prop.xml

import com.tanner.base.XmlUtil
import com.tanner.dbdriver.entity.DatabaseDriverInfo
import com.tanner.dbdriver.entity.DatabaseDriverSetInfo
import com.tanner.dbdriver.entity.DriverInfo
import com.tanner.prop.entity.ClusterInfo
import com.tanner.prop.entity.DataSourceMeta
import com.tanner.prop.entity.DomainInfo
import com.tanner.prop.entity.IpAndPort
import com.tanner.prop.entity.PropInfo
import com.tanner.prop.entity.SingleServerInfo
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/**
 * Pure-Kotlin read-only DOM parser for UAP/NC/NCC/YonBIP (Classic) `prop.xml` and `dbdriverset.xml`.
 *
 * All mutations to `prop.xml` are delegated to the NC Home's built-in `sysConfig` tool so the plugin
 * never risks corrupting version-specific tags, encodings, or encryption formats.
 */
class PropXml {

    private val fallbackDriverSetPath = "/bin/dbdriverset.xml"
    private val primaryDriverSetPath = "/ierp/bin/dbdriverset.xml"

    @Throws(Exception::class)
    fun loadPropInfo(propfile: String): PropInfo = loadPropInfo(File(propfile))

    @Throws(Exception::class)
    fun loadPropInfo(propfile: File): PropInfo =
        loadPropInfo(Files.readAllBytes(propfile.toPath()))

    @Throws(Exception::class)
    fun loadPropInfo(content: ByteArray): PropInfo =
        parsePropInfo(parsePropDocument(content))

    @Throws(Exception::class)
    fun getDSMetaWithDesign(propfile: String, uapHomePath: String?): Array<DataSourceMeta> =
        withDesign(loadPropInfo(propfile).getDataSource(uapHomePath))

    @Throws(Exception::class)
    fun getDSMetaWithDesign(content: ByteArray, uapHomePath: String?): Array<DataSourceMeta> =
        withDesign(loadPropInfo(content).getDataSource(uapHomePath))

    @Throws(Exception::class)
    fun getDriverSet(nchome: String): DatabaseDriverSetInfo {
        var file = File(nchome + primaryDriverSetPath)
        if (!file.exists()) {
            file = File(nchome + fallbackDriverSetPath)
        }
        if (!file.exists()) {
            throw IllegalArgumentException("Configuration file not found")
        }
        val doc = XmlUtil.parse(file)
        val root = doc.documentElement ?: return DatabaseDriverSetInfo().apply { database = emptyArray() }
        val dbElements = childElements(root, "database")
        if (dbElements.size == 1 && isNullArrayElement(dbElements[0])) {
            return DatabaseDriverSetInfo().apply { database = null }
        }
        val databases = Array(dbElements.size) { idx ->
            val dbEl = dbElements[idx]
            DatabaseDriverInfo().apply {
                databaseType = childTextOrNull(dbEl, "databaseType")
                val driverElements = childElements(dbEl, "driver")
                database = if (driverElements.size == 1 && isNullArrayElement(driverElements[0])) {
                    null
                } else {
                    Array(driverElements.size) { dIdx ->
                        val drvEl = driverElements[dIdx]
                        DriverInfo().apply {
                            driverType = childTextOrNull(drvEl, "driverType")
                            driverLib = childTextOrNull(drvEl, "driverLib")
                            driverClass = childTextOrNull(drvEl, "driverClass")
                            driverUrl = childTextOrNull(drvEl, "driverUrl")
                            maxCon = childIntOrNull(drvEl, "maxCon")
                            minCon = childIntOrNull(drvEl, "minCon")
                        }
                    }
                }
            }
        }
        return DatabaseDriverSetInfo().apply { database = databases }
    }

    private fun withDesign(metas: Array<DataSourceMeta>): Array<DataSourceMeta> {
        if (metas.isEmpty()) {
            return emptyArray()
        }
        val result = metas.copyOf()
        for (i in result.indices) {
            if ("design" == result[i].dataSourceName) {
                if (i != 0) {
                    val tmp = result[i]
                    result[i] = result[0]
                    result[0] = tmp
                }
                return result
            }
        }
        val clonedDesign = (result[0].clone() as DataSourceMeta).apply {
            dataSourceName = "design"
            isBase = false
        }
        return Array(result.size + 1) { index ->
            if (index == 0) clonedDesign else result[index - 1]
        }
    }

    private fun parsePropDocument(bytes: ByteArray): Document {
        try {
            return XmlUtil.parse(ByteArrayInputStream(bytes))
        } catch (primaryError: Exception) {
            val probeAscii = String(bytes, StandardCharsets.ISO_8859_1)
            if (probeAscii.contains("<!DOCTYPE", ignoreCase = true) ||
                probeAscii.contains("<!ENTITY", ignoreCase = true)
            ) {
                throw primaryError
            }
            // Recover from historically damaged prop.xml files (e.g. duplicate <?xml ...?> prologs or trailing elements
            // after </root>), still routing strictly through XmlUtil's secure parser.
            val charset = detectDeclaredCharset(probeAscii)
            val decoded = String(bytes, charset)
            val rootMatch = ROOT_BLOCK_REGEX.find(decoded) ?: throw primaryError
            val sanitized = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + rootMatch.value
            return XmlUtil.parse(ByteArrayInputStream(sanitized.toByteArray(StandardCharsets.UTF_8)))
        }
    }

    private fun detectDeclaredCharset(probeAscii: String): Charset {
        val head = probeAscii.take(200).lowercase()
        return if (head.contains("gb2312") || head.contains("gbk") || head.contains("gb18030")) {
            runCatching { Charset.forName("GBK") }.getOrDefault(StandardCharsets.UTF_8)
        } else {
            StandardCharsets.UTF_8
        }
    }

    private fun parsePropInfo(doc: Document): PropInfo {
        val root = doc.documentElement ?: return PropInfo()
        return PropInfo().apply {
            isEnableHotDeploy = childBoolean(root, "enableHotDeploy", false)
            isEncode = childBoolean(root, "isEncode", false)
            fdbPath = childTextOrNull(root, "fdbPath")
            tokenSeed = childTextOrNull(root, "tokenSeed")
            priviledgedToken = childTextOrNull(root, "priviledgedToken")
            domain = childElement(root, "domain")?.takeIf { !isNullElement(it) }?.let { parseDomainInfo(it) }
            rawDataSources = parseDataSources(root)
        }
    }

    private fun parseDomainInfo(domainEl: Element): DomainInfo {
        return DomainInfo().apply {
            server = childElement(domainEl, "server")?.takeIf { !isNullElement(it) }?.let { parseSingleServer(it) }
            cluster = childElement(domainEl, "cluster")?.takeIf { !isNullElement(it) }?.let { clusterEl ->
                ClusterInfo().apply {
                    protocol = childTextOrNull(clusterEl, "protocol")
                    mgr = childElement(clusterEl, "mgr")?.takeIf { !isNullElement(it) }?.let { parseSingleServer(it) }
                    val serverEls = childElements(clusterEl, "servers")
                    servers = if (serverEls.isEmpty() || (serverEls.size == 1 && isNullArrayElement(serverEls[0]))) {
                        null
                    } else {
                        Array(serverEls.size) { i -> parseSingleServer(serverEls[i]) }
                    }
                }
            }
        }
    }

    private fun parseSingleServer(serverEl: Element): SingleServerInfo {
        return SingleServerInfo().apply {
            name = childTextOrNull(serverEl, "name")
            http = parseEndpoints(serverEl, "http")
            https = parseEndpoints(serverEl, "https")
            ajp = parseEndpoints(serverEl, "ajp")
        }
    }

    private fun parseEndpoints(parent: Element, tagName: String): Array<IpAndPort>? {
        val elements = childElements(parent, tagName)
        if (elements.isEmpty() || (elements.size == 1 && isNullArrayElement(elements[0]))) {
            return null
        }
        val list = ArrayList<IpAndPort>(elements.size)
        for (el in elements) {
            if (isNullElement(el)) continue
            list.add(
                IpAndPort().apply {
                    address = childTextOrNull(el, "address")
                    port = childIntOrNull(el, "port")
                }
            )
        }
        return if (list.isEmpty()) null else list.toTypedArray()
    }

    private fun parseDataSources(root: Element): Array<DataSourceMeta> {
        val dsElements = childElements(root, "dataSource")
        if (dsElements.isEmpty() || (dsElements.size == 1 && isNullArrayElement(dsElements[0]))) {
            return emptyArray()
        }
        val list = ArrayList<DataSourceMeta>(dsElements.size)
        for (el in dsElements) {
            if (isNullElement(el) || isNullArrayElement(el)) continue
            val meta = DataSourceMeta().apply {
                childElement(el, "dataSourceName")?.let { dataSourceName = elementTextOrNull(it) }
                childElement(el, "oidMark")?.let { oidMark = elementTextOrNull(it) }
                childElement(el, "databaseUrl")?.let { databaseUrl = elementTextOrNull(it) }
                childElement(el, "user")?.let { user = elementTextOrNull(it) }
                childElement(el, "password")?.let { password = elementTextOrNull(it) }
                childElement(el, "driverClassName")?.let { driverClassName = elementTextOrNull(it) }
                childElement(el, "databaseType")?.let { databaseType = elementTextOrNull(it) }
                childIntOrNull(el, "maxCon")?.let { maxCon = it }
                childIntOrNull(el, "minCon")?.let { minCon = it }
                childElement(el, "dataSourceClassName")?.let { dataSourceClassName = elementTextOrNull(it) }
                childElement(el, "xaDataSourceClassName")?.let { xaDataSourceClassName = elementTextOrNull(it) }
                childIntOrNull(el, "conIncrement")?.let { conIncrement = it }
                childIntOrNull(el, "conInUse")?.let { conInUse = it }
                childIntOrNull(el, "conIdle")?.let { conIdle = it }
                isBase = childBoolean(el, "isBase", false)
            }
            list.add(meta)
        }
        return list.toTypedArray()
    }

    private fun childElement(parent: Element, tagName: String): Element? {
        var node = parent.firstChild
        while (node != null) {
            if (node is Element && node.tagName == tagName) {
                return node
            }
            node = node.nextSibling
        }
        return null
    }

    private fun childElements(parent: Element, tagName: String): List<Element> {
        val result = ArrayList<Element>()
        var node = parent.firstChild
        while (node != null) {
            if (node is Element && node.tagName == tagName) {
                result.add(node)
            }
            node = node.nextSibling
        }
        return result
    }

    private fun isNullElement(element: Element): Boolean =
        element.getAttribute("value") == "null"

    private fun isNullArrayElement(element: Element): Boolean =
        element.getAttribute("arrayValue") == "null"

    private fun elementTextOrNull(element: Element): String? {
        if (isNullElement(element)) {
            return null
        }
        val text = element.textContent?.trim() ?: return ""
        return if (text == "null") null else text
    }

    private fun childTextOrNull(parent: Element, tagName: String): String? {
        val el = childElement(parent, tagName) ?: return null
        return elementTextOrNull(el)
    }

    private fun childIntOrNull(parent: Element, tagName: String): Int? =
        childTextOrNull(parent, tagName)?.takeIf { it.isNotEmpty() }?.toIntOrNull()

    private fun childBoolean(parent: Element, tagName: String, defaultValue: Boolean): Boolean =
        childTextOrNull(parent, tagName)?.takeIf { it.isNotEmpty() }?.toBooleanStrictOrNull() ?: defaultValue

    companion object {
        private val ROOT_BLOCK_REGEX = Regex("<root\\b[\\s\\S]*?</root>")
    }
}
