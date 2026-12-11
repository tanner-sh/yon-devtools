package com.tanner.bip.ypr

import com.tanner.base.SafeYamlCodec
import com.tanner.bip.deps.BipMavenSettingsService
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Properties
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * Data model, SnakeYAML 2.x serializer/deserializer, V5/V6/R6 generation rules,
 * `setup/deploy/standard.xml` generator, and legacy `properties -> yaml` migrator for YonBIP Flagship YPR discs.
 */
object YprProductYamlModel {

    const val DISKS_ROOT_DIR_NAME: String = "disks"
    const val PRODUCT_YAML_FILE_NAME: String = "product.yaml"
    const val LEGACY_PROPERTIES_FILE_NAME: String = "product.properties"
    const val LEGACY_APP_PROPERTIES_FILE_NAME: String = "application.properties"
    const val LEGACY_DISK_APP_PROPERTIES_REL: String = "disk/application.properties"
    const val LEGACY_DISK_STANDARD_XML_REL: String = "disk/setup/deploy/standard.xml"
    const val STANDARD_DEPLOY_XML_REL: String = "setup/deploy/standard.xml"
    const val LOCAL_YMS_JSON_REL: String = "setup/yms.json"

    private val OLD_VERSION_MARKERS = listOf(
        "R2_2302", "R1_2212", "R5_2312", "R1_2211",
        "R1_2205", "R1_2207", "R1_2208", "R1_2209", "R1_22011", "YonBIP202"
    )
    private val FIXED_VERSION_INNER_CODES: Map<String, String> = mapOf(
        "iuap.V6.R5_2312" to "0006052312",
        "YonBIP.V3.R5_2312" to "0103052312",
        "p.V3.R5_2312" to "0303052312",
        "c.V3.R5_2312" to "0403052312",
        "i.V3.R5_2312" to "0503052312",
        "iuap.V6.R6_2407" to "0006062407",
        "YonBIP.V3.R6_2407" to "0103062407",
        "p.V3.R6_2407" to "0303062407",
        "c.V3.R6_2407" to "0403062407",
        "i.V3.R6_2407" to "0503062407"
    )
    private val PRODUCT_LINE_INNER_PREFIX: Map<String, String> = mapOf(
        "iuap" to "00",
        "yonbip" to "01",
        "p" to "03",
        "c" to "04",
        "i" to "05",
        "tc" to "06"
    )
    private val ECO_PARENT_MAJOR_REGEX = Regex(
        "<artifactId>\\s*yonbip-eco-parent\\s*</artifactId>\\s*<version>\\s*(\\d+)\\.",
        RegexOption.DOT_MATCHES_ALL
    )
    private val YMS_MAJOR_PROP_REGEX = Regex("<yms\\.version>\\s*(\\d+)\\.")

    enum class YprPlatformGeneration(
        val versionSuffix: String,
        val displayLabel: String,
        val defaultNeedMultilang: Boolean
    ) {
        V6_2605("6.0.2605", "YonBIP 旗舰版 V6 (6.0.2605)", true),
        V5_2507("5.0.2507", "YonBIP 旗舰版 V5 (5.0.2507)", false),
        V3_R6_2407("V3.R6_2407", "YonBIP 旗舰版 R6 (V3.R6_2407)", false),
        CUSTOM("", "自定义版本 (手动填写 showVersion)", false);

        fun buildShowVersion(productLineCode: String): String {
            val prefix = productLineCode.trim().ifEmpty { "c" }
            return if (versionSuffix.isEmpty()) prefix else "$prefix.$versionSuffix"
        }

        companion object {
            @JvmStatic
            fun detectFromShowVersion(showVersion: String?): YprPlatformGeneration {
                val v = showVersion?.trim().orEmpty()
                return when {
                    v.endsWith(".6.0.2605") || v == "6.0.2605" -> V6_2605
                    v.endsWith(".5.0.2507") || v == "5.0.2507" -> V5_2507
                    v.endsWith(".V3.R6_2407") || v.contains("R6_2407") -> V3_R6_2407
                    else -> CUSTOM
                }
            }

            @JvmStatic
            fun guessDefaultForProjectName(projectName: String?): YprPlatformGeneration {
                val lower = projectName?.lowercase().orEmpty()
                return when {
                    lower.contains("v5") || lower.contains("2507") -> V5_2507
                    lower.contains("r6") || lower.contains("2407") -> V3_R6_2407
                    else -> V6_2605
                }
            }
        }
    }

    enum class YprProductLinePreset(
        val code: String,
        val lineName: String,
        val domainCloud: String,
        val domainCloudName: String,
        val domain: String,
        val domainName: String,
        val displayLabel: String
    ) {
        CUSTOM_DEV("c", "客开产品", "udm-domain", "客开领域", "udm", "客开产品", "客开产品线 (c)"),
        ECOSYSTEM("p", "生态产品", "", "", "", "", "生态产品线 (p)"),
        INDUSTRY("i", "行业产品", "", "", "", "", "行业产品线 (i)");

        companion object {
            @JvmStatic
            fun fromCode(code: String?, fallbackFromDiscCode: String? = null): YprProductLinePreset {
                val normalized = code?.trim()?.lowercase().orEmpty()
                when (normalized) {
                    "p" -> return ECOSYSTEM
                    "i" -> return INDUSTRY
                    "c" -> return CUSTOM_DEV
                }
                val prefix = fallbackFromDiscCode?.trim()?.lowercase().orEmpty()
                return when {
                    prefix.startsWith("p-") || prefix.startsWith("p.") -> ECOSYSTEM
                    prefix.startsWith("i-") || prefix.startsWith("i.") -> INDUSTRY
                    else -> CUSTOM_DEV
                }
            }
        }
    }

    data class YprYmsConfig(
        var ymsConsoleUrl: String = "",
        var ymsConsoleEnv: String = "dev",
        var ymsConsoleAccessKey: String = "",
        var ymsConsoleAccessSecret: String = "",
        var ymsConsoleTenantId: String = "",
        var authenticationMethod: String = "AKAS"
    ) {
        val extraFields: MutableMap<String, Any?> = LinkedHashMap()

        fun deepCopy(): YprYmsConfig = copy().also {
            it.extraFields.putAll(extraFields)
        }
    }

    data class YprDependencyItem(
        var code: String = "",
        var name: String = "",
        var type: String = "APPLICATION",
        var productLine: String = "",
        var productLineName: String = "",
        var domain: String = "",
        var domainName: String = "",
        var subDomain: String = "",
        var subDomainName: String = "",
        var orderBy: Int = 0,
        var installFlag: Boolean = true
    ) {
        val extraFields: MutableMap<String, Any?> = LinkedHashMap()

        fun deepCopy(): YprDependencyItem = copy().also {
            it.extraFields.putAll(extraFields)
        }
    }

    data class YprProductConfig(
        var code: String = "",
        var name: String = "",
        var description: String = "",
        var showVersion: String = "c.6.0.2605",
        var productLineCode: String = "c",
        var productLine: String = "客开产品",
        var domainCloud: String = "udm-domain",
        var domainCloudName: String = "客开领域",
        var domain: String = "udm",
        var domainName: String = "客开产品",
        var address: String = "/",
        var needMultilang: Boolean = true,
        var mulanguage: MutableMap<String, Any> = LinkedHashMap(),
        var ymsConfig: YprYmsConfig = YprYmsConfig(),
        var dependencies: MutableList<YprDependencyItem> = mutableListOf()
    ) {
        val extraFields: MutableMap<String, Any?> = LinkedHashMap()

        fun deepCopy(): YprProductConfig = copy(
            mulanguage = LinkedHashMap(mulanguage),
            ymsConfig = ymsConfig.deepCopy(),
            dependencies = dependencies.map { it.deepCopy() }.toMutableList()
        ).also {
            it.extraFields.putAll(extraFields)
        }
    }

    private val MANAGED_ROOT_KEYS = setOf(
        "code", "name", "description", "showVersion", "productLineCode", "productLine",
        "domainCloud", "domainCloudName", "domain", "domainName", "address",
        "needMultilang", "mulanguage", "ymsConfig", "dependencies"
    )
    private val MANAGED_YMS_KEYS = setOf(
        "ymsConsoleUrl", "ymsConsoleEnv", "ymsConsoleAccessKey", "ymsConsoleAccessSecret",
        "ymsConsoleTenantId", "authenticationMethod"
    )
    private val MANAGED_DEP_KEYS = setOf(
        "code", "name", "type", "productLine", "productLineName",
        "domain", "domainName", "subDomain", "subDomainName", "orderBy", "installFlag"
    )

    /**
     * Mirrors `com.yonyou.iuap.ypr.common.utils.YPRUtils.checkAfter2605(showVersion)`:
     * V6 (`6.0.2605`+) uses `<code_showVersion>.<serialNum>.tar.gz` (dot delimiter) and `needMultilang = true`,
     * whereas V5 (`5.0.2507`) and R6 (`R6_2407`) use `<code_showVersion>_<serialNum>.tar.gz` (underscore delimiter).
     */
    @JvmStatic
    fun isAfter2605(showVersion: String?): Boolean {
        val v = showVersion?.trim().orEmpty()
        if (v.isEmpty()) return false
        if (OLD_VERSION_MARKERS.any { v.contains(it) }) return false
        if (v.contains("R6_2407") || v.contains("0.2507")) return false
        return true
    }

    /**
     * Extracts the pure baseline serial number whether the user enters a raw serial number
     * (e.g. `26080101`) or a full baseline tar.gz artifact name
     * (e.g. `c-demo_c.6.0.2605.26080101.tar.gz` for V6, or `c-demo_c.5.0.2507_25090101.tar.gz` for V5).
     */
    @JvmStatic
    fun normalizeBaselineSerialNum(rawInput: String?, showVersion: String?): String {
        val cleaned = rawInput?.trim().orEmpty().removeSuffix(".tar.gz").trim()
        if (cleaned.isEmpty()) return ""
        // If user pasted a full package identifier containing productCode_showVersion...
        if (cleaned.contains('_')) {
            return if (isAfter2605(showVersion) && cleaned.contains('.')) {
                cleaned.substringAfterLast('.')
            } else {
                cleaned.substringAfterLast('_')
            }
        }
        return cleaned
    }

    /**
     * Mirrors `YPRProductXml.readByProductYaml` strict check:
     * unless `showVersion` starts with `YonBIP2`, it must have at least 3 dot-separated segments
     * and the 1st segment must equal `productLineCode`.
     */
    @JvmStatic
    fun validateVersionAndProductLine(showVersion: String?, productLineCode: String?): String? {
        val ver = showVersion?.trim().orEmpty()
        if (ver.isEmpty()) {
            return "展示版本号 (showVersion) 不能为空"
        }
        if (ver.startsWith("YonBIP2")) {
            return null
        }
        val parts = ver.split(".")
        if (parts.size < 3 || parts.any { it.isBlank() }) {
            return "展示版本号格式应为 <产品线>.<主版本>.<里程碑>（例如 V5 为 c.5.0.2507，V6 为 c.6.0.2605）"
        }
        val lineCode = productLineCode?.trim().orEmpty()
        if (lineCode.isEmpty()) {
            return "产品线编码 (productLineCode) 不能为空（客开填 c，生态填 p，行业填 i）"
        }
        if (parts[0] != lineCode) {
            return "展示版本号前缀 (${parts[0]}) 必须与产品线编码 ($lineCode) 一致，否则制盘引擎会校验报错"
        }
        return null
    }

    @JvmStatic
    fun applyPresetToConfig(
        config: YprProductConfig,
        generation: YprPlatformGeneration,
        linePreset: YprProductLinePreset
    ) {
        config.productLineCode = linePreset.code
        config.productLine = linePreset.lineName
        if (linePreset == YprProductLinePreset.CUSTOM_DEV) {
            if (config.domainCloud.isBlank()) config.domainCloud = linePreset.domainCloud
            if (config.domainCloudName.isBlank()) config.domainCloudName = linePreset.domainCloudName
            if (config.domain.isBlank()) config.domain = linePreset.domain
            if (config.domainName.isBlank()) config.domainName = linePreset.domainName
        }
        if (generation != YprPlatformGeneration.CUSTOM) {
            config.showVersion = generation.buildShowVersion(linePreset.code)
            config.needMultilang = generation.defaultNeedMultilang
        }
    }

    @JvmStatic
    @JvmOverloads
    fun toYaml(config: YprProductConfig, includeSecrets: Boolean = false): String {
        val root = LinkedHashMap<String, Any?>()
        root["code"] = config.code
        root["name"] = config.name
        root["description"] = config.description.ifBlank { config.name.ifBlank { config.code } }
        root["showVersion"] = config.showVersion
        root["productLineCode"] = config.productLineCode
        root["productLine"] = config.productLine
        root["domainCloud"] = config.domainCloud
        root["domainCloudName"] = config.domainCloudName
        root["domain"] = config.domain
        root["domainName"] = config.domainName
        root["address"] = config.address.ifBlank { "/" }
        root["needMultilang"] = config.needMultilang
        if (config.mulanguage.isNotEmpty()) {
            root["mulanguage"] = config.mulanguage
        }

        val ymsMap = LinkedHashMap<String, Any?>()
        ymsMap["ymsConsoleUrl"] = config.ymsConfig.ymsConsoleUrl
        ymsMap["ymsConsoleEnv"] = config.ymsConfig.ymsConsoleEnv.ifBlank { "dev" }
        ymsMap["ymsConsoleAccessKey"] = config.ymsConfig.ymsConsoleAccessKey
        ymsMap["ymsConsoleAccessSecret"] = if (includeSecrets) config.ymsConfig.ymsConsoleAccessSecret else ""
        ymsMap["ymsConsoleTenantId"] = config.ymsConfig.ymsConsoleTenantId
        if (config.ymsConfig.authenticationMethod.isNotBlank()) {
            ymsMap["authenticationMethod"] = config.ymsConfig.authenticationMethod.uppercase()
        }
        for ((k, v) in config.ymsConfig.extraFields) {
            if (k !in MANAGED_YMS_KEYS) {
                ymsMap[k] = v
            }
        }
        root["ymsConfig"] = ymsMap

        val depsList = config.dependencies.mapIndexed { idx, dep ->
            LinkedHashMap<String, Any?>().apply {
                put("code", dep.code)
                put("name", dep.name.ifBlank { dep.code })
                put("type", dep.type.ifBlank { "APPLICATION" })
                put("productLine", dep.productLine.ifBlank { config.productLineCode.ifBlank { "c" } })
                put("productLineName", dep.productLineName.ifBlank { config.productLine.ifBlank { "客开产品" } })
                put("domain", dep.domain.ifBlank { config.domainCloud.ifBlank { "udm-domain" } })
                put("domainName", dep.domainName.ifBlank { config.domainCloudName.ifBlank { "客开领域" } })
                put("subDomain", dep.subDomain.ifBlank { config.domain.ifBlank { "udm" } })
                put("subDomainName", dep.subDomainName.ifBlank { config.domainName.ifBlank { "客开产品" } })
                put("orderBy", if (dep.orderBy != 0) dep.orderBy else idx)
                put("installFlag", dep.installFlag)
                for ((k, v) in dep.extraFields) {
                    if (k !in MANAGED_DEP_KEYS) {
                        put(k, v)
                    }
                }
            }
        }
        root["dependencies"] = depsList
        for ((k, v) in config.extraFields) {
            if (k !in MANAGED_ROOT_KEYS) {
                root[k] = v
            }
        }

        return SafeYamlCodec.dumpMap(root)
    }

    @JvmStatic
    @Suppress("UNCHECKED_CAST")
    fun fromYaml(yamlContent: String): YprProductConfig {
        if (yamlContent.isBlank()) {
            return YprProductConfig()
        }
        val map = (SafeYamlCodec.load(yamlContent) as? Map<String, Any?>) ?: return YprProductConfig()

        val ymsRaw = map["ymsConfig"] as? Map<String, Any?> ?: emptyMap()
        val ymsConfig = YprYmsConfig(
            ymsConsoleUrl = ymsRaw.str("ymsConsoleUrl"),
            ymsConsoleEnv = ymsRaw.str("ymsConsoleEnv").ifBlank { "dev" },
            ymsConsoleAccessKey = ymsRaw.str("ymsConsoleAccessKey"),
            ymsConsoleAccessSecret = ymsRaw.str("ymsConsoleAccessSecret"),
            ymsConsoleTenantId = ymsRaw.str("ymsConsoleTenantId"),
            authenticationMethod = ymsRaw.str("authenticationMethod").ifBlank { "AKAS" }
        ).also { yc ->
            for ((k, v) in ymsRaw) {
                if (k !in MANAGED_YMS_KEYS) {
                    yc.extraFields[k] = v
                }
            }
        }

        val depsRaw = map["dependencies"] as? Iterable<*> ?: emptyList<Any>()
        val deps = mutableListOf<YprDependencyItem>()
        for (item in depsRaw) {
            val dm = item as? Map<String, Any?> ?: continue
            val depCode = dm.str("code")
            if (depCode.isBlank()) continue
            deps.add(
                YprDependencyItem(
                    code = depCode,
                    name = dm.str("name").ifBlank { depCode },
                    type = dm.str("type").ifBlank { "APPLICATION" },
                    productLine = dm.str("productLine"),
                    productLineName = dm.str("productLineName"),
                    domain = dm.str("domain"),
                    domainName = dm.str("domainName"),
                    subDomain = dm.str("subDomain"),
                    subDomainName = dm.str("subDomainName"),
                    orderBy = dm.intVal("orderBy", deps.size),
                    installFlag = dm.boolVal("installFlag", true)
                ).also { dep ->
                    for ((k, v) in dm) {
                        if (k !in MANAGED_DEP_KEYS) {
                            dep.extraFields[k] = v
                        }
                    }
                }
            )
        }

        val showVer = map.str("showVersion").ifBlank { "c.6.0.2605" }
        val inferredLine = showVer.substringBefore('.', "").takeIf { it in setOf("c", "p", "i") }.orEmpty()
        val lineCode = map.str("productLineCode").ifBlank { inferredLine.ifBlank { "c" } }
        val linePreset = YprProductLinePreset.fromCode(lineCode)
        val defaultMultilang = isAfter2605(showVer)
        val rawMulang = (map["mulanguage"] as? Map<String, Any>)?.let { LinkedHashMap(it) } ?: LinkedHashMap()

        return YprProductConfig(
            code = map.str("code"),
            name = map.str("name"),
            description = map.str("description"),
            showVersion = showVer,
            productLineCode = lineCode,
            productLine = map.str("productLine").ifBlank { linePreset.lineName },
            domainCloud = map.str("domainCloud"),
            domainCloudName = map.str("domainCloudName"),
            domain = map.str("domain"),
            domainName = map.str("domainName"),
            address = map.str("address").ifBlank { "/" },
            needMultilang = map.boolVal("needMultilang", defaultMultilang),
            mulanguage = rawMulang,
            ymsConfig = ymsConfig,
            dependencies = deps
        ).also { cfg ->
            for ((k, v) in map) {
                if (k !in MANAGED_ROOT_KEYS) {
                    cfg.extraFields[k] = v
                }
            }
        }
    }

    @JvmStatic
    fun migrateFromProperties(propertiesContent: String): YprProductConfig {
        val props = Properties()
        props.load(StringReader(propertiesContent))
        return migrateFromProperties(props)
    }

    @JvmStatic
    fun migrateFromProperties(props: Properties): YprProductConfig {
        fun prop(vararg keys: String): String =
            keys.firstNotNullOfOrNull { k -> props.getProperty(k)?.trim()?.takeIf { it.isNotEmpty() } }.orEmpty()

        val code = prop("code", "productCode", "product.code")
        // In disk/application.properties, `productLine=c` is the 1-char code and `productLineName=客开产品` is the display name!
        val rawProductLine = prop("productLine")
        val explicitLineCode = prop("productLineCode", "product.productLineCode").ifBlank {
            rawProductLine.takeIf { it.lowercase() in setOf("c", "p", "i") }.orEmpty()
        }
        val linePreset = YprProductLinePreset.fromCode(explicitLineCode, fallbackFromDiscCode = code)

        val majorVer = prop("majorVersion", "product.majorVersion")
        val rawVer = prop("showVersion", "product.showVersion", "version")
        val normalizedVer = when {
            rawVer.isBlank() -> "${linePreset.code}.5.0.2507"
            rawVer.startsWith("YonBIP2") || rawVer.count { it == '.' } >= 2 -> rawVer
            majorVer.isNotBlank() -> "${linePreset.code}.$majorVer.$rawVer"
            else -> "${linePreset.code}.$rawVer"
        }

        val hasSubDomainFormat = prop("subDomain", "subDomainName", "productLineName").isNotBlank()
        val resolvedProductLineName = if (hasSubDomainFormat) {
            prop("productLineName").ifBlank { linePreset.lineName }
        } else {
            prop("productLineName", "productLine", "product.productLine")
                .takeIf { it.lowercase() !in setOf("c", "p", "i") }
                ?: linePreset.lineName
        }
        val resolvedDomainCloud = if (hasSubDomainFormat) {
            prop("domainCloud", "domain").ifBlank { linePreset.domainCloud }
        } else {
            prop("domainCloud", "product.domainCloud").ifBlank { linePreset.domainCloud }
        }
        val resolvedDomainCloudName = if (hasSubDomainFormat) {
            prop("domainCloudName", "domainName").ifBlank { linePreset.domainCloudName }
        } else {
            prop("domainCloudName", "product.domainCloudName").ifBlank { linePreset.domainCloudName }
        }
        val resolvedDomain = if (hasSubDomainFormat) {
            prop("subDomain").ifBlank { linePreset.domain }
        } else {
            prop("domain", "product.domain", "subDomain").ifBlank { linePreset.domain }
        }
        val resolvedDomainName = if (hasSubDomainFormat) {
            prop("subDomainName").ifBlank { linePreset.domainName }
        } else {
            prop("domainName", "product.domainName", "subDomainName").ifBlank { linePreset.domainName }
        }

        val moduleCodes = prop("dependencies", "modules", "product.modules")
            .split(',', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val deps = moduleCodes.mapIndexed { idx, mod ->
            YprDependencyItem(
                code = mod,
                name = prop("module.$mod.name").ifBlank { mod },
                type = prop("module.$mod.type").ifBlank { "APPLICATION" },
                productLine = linePreset.code,
                productLineName = resolvedProductLineName,
                domain = resolvedDomainCloud,
                domainName = resolvedDomainCloudName,
                subDomain = resolvedDomain,
                subDomainName = resolvedDomainName,
                orderBy = idx,
                installFlag = true
            )
        }.toMutableList()

        return YprProductConfig(
            code = code,
            name = prop("name", "productName", "product.name").ifBlank { code },
            description = prop("description", "product.description"),
            showVersion = normalizedVer,
            productLineCode = linePreset.code,
            productLine = resolvedProductLineName,
            domainCloud = resolvedDomainCloud,
            domainCloudName = resolvedDomainCloudName,
            domain = resolvedDomain,
            domainName = resolvedDomainName,
            address = prop("address", "product.address").ifBlank { "/" },
            needMultilang = isAfter2605(normalizedVer),
            ymsConfig = YprYmsConfig(
                ymsConsoleUrl = prop("ymsConfig.ymsConsoleUrl", "yms.console.url", "ymsConsoleUrl"),
                ymsConsoleEnv = prop("ymsConfig.ymsConsoleEnv", "yms.console.env", "ymsConsoleEnv").ifBlank { "dev" },
                ymsConsoleAccessKey = prop("ymsConfig.ymsConsoleAccessKey", "yms.console.accessKey", "ymsConsoleAccessKey"),
                ymsConsoleAccessSecret = prop("ymsConfig.ymsConsoleAccessSecret", "yms.console.accessSecret", "ymsConsoleAccessSecret"),
                ymsConsoleTenantId = prop("ymsConfig.ymsConsoleTenantId", "ymsConsoleTenantId")
            ),
            dependencies = deps
        )
    }

    /**
     * Renders `application.properties` compatible with `com.yonyou.iuap:iuap-ypr-ctl:1.0-SNAPSHOT`
     * alongside `product.yaml` (`iuap-ypr-ctl-v2`), so both v1 and v2 YPR engines run seamlessly.
     */
    @JvmStatic
    @JvmOverloads
    fun toLegacyApplicationProperties(
        config: YprProductConfig,
        localYmsJsonPath: Path? = null,
        includeSecrets: Boolean = false
    ): String {
        val lineCode = config.productLineCode.trim().ifEmpty { "c" }
        val linePreset = YprProductLinePreset.fromCode(lineCode, config.code)
        val (majorVer, milestoneVer, innerCode) = splitVersionAndInnerCode(config.showVersion, lineCode)

        return buildString {
            appendLine("# Auto-generated by Yon DevTools (synchronized with product.yaml)")
            if (localYmsJsonPath != null) {
                val normalizedPath = localYmsJsonPath.toAbsolutePath().toString().replace("\\", "\\\\")
                appendLine("yms.config.path=$normalizedPath")
                if (config.ymsConfig.ymsConsoleUrl.isNotBlank()) {
                    appendLine("yms.console.url=${config.ymsConfig.ymsConsoleUrl.trim()}")
                    appendLine("yms.console.accessKey=${config.ymsConfig.ymsConsoleAccessKey.trim()}")
                    val secretVal = if (includeSecrets) config.ymsConfig.ymsConsoleAccessSecret.trim() else ""
                    appendLine("yms.console.accessSecret=$secretVal")
                }
            }
            // Keep yms.console.env for patch metadata while omitting yms.console.url when localYmsJsonPath is absent,
            // preventing legacy v1 iuap-ypr-ctl from calling the deprecated V3 `/api/v2/ymsConfig/installer/generator/config` (HTTP 404 on V5/V6).
            appendLine("yms.console.env=${config.ymsConfig.ymsConsoleEnv.ifBlank { "dev" }}")
            appendLine("productLine=$lineCode")
            appendLine("productLineName=${config.productLine.ifBlank { linePreset.lineName }}")
            appendLine("domain=${config.domainCloud.ifBlank { linePreset.domainCloud.ifBlank { "udm-domain" } }}")
            appendLine("domainName=${config.domainCloudName.ifBlank { linePreset.domainCloudName.ifBlank { "客开领域" } }}")
            appendLine("subDomain=${config.domain.ifBlank { linePreset.domain.ifBlank { "udm" } }}")
            appendLine("subDomainName=${config.domainName.ifBlank { linePreset.domainName.ifBlank { "客开产品" } }}")
            appendLine("productCode=${config.code}")
            appendLine("productName=${config.name.ifBlank { config.code }}")
            appendLine("address=${config.address.ifBlank { "/" }}")
            appendLine("majorVersion=$majorVer")
            appendLine("version=$milestoneVer")
            appendLine("innerCode=$innerCode")
            appendLine("description=${config.description.ifBlank { config.name.ifBlank { config.code } }}")
        }
    }

    /**
     * Mirrors `com.yonyou.iuap.ypr.ctl.plugins.po.enums.YPRVersionEnum.getInnerCode(showVersion)` and
     * `YPRUtils.calculationMarjorVersionInnerCode` / `calculationVersionInnerCode`:
     * - R6 (`c.V3.R6_2407`) -> `majorVersion="V3"`, `version="R6_2407"`, `innerCode="0403062407"` (10 digits)
     * - V5 (`c.5.0.2507`)   -> `majorVersion="5"`,  `version="0.2507"`,  `innerCode="10405002507"` (11 digits, leading `1`)
     * - V6 (`c.6.0.2605`)   -> `majorVersion="6"`,  `version="0.2605"`,  `innerCode="10406002605"` (11 digits, leading `1`)
     */
    @JvmStatic
    @JvmOverloads
    fun computeInnerCode(showVersion: String, fallbackProductLineCode: String = "c"): String =
        splitVersionAndInnerCode(showVersion, fallbackProductLineCode).third

    internal fun splitVersionAndInnerCode(showVersion: String, productLineCode: String): Triple<String, String, String> {
        val cleanShow = showVersion.trim()
        val parts = cleanShow.split(".").filter { it.isNotEmpty() }
        val resolvedLine = (parts.firstOrNull()?.takeIf { PRODUCT_LINE_INNER_PREFIX.containsKey(it.lowercase()) }
            ?: productLineCode.trim().ifEmpty { "c" })
        val basePrefix = PRODUCT_LINE_INNER_PREFIX[resolvedLine.lowercase()] ?: "04"

        FIXED_VERSION_INNER_CODES[cleanShow]?.let { fixedInner ->
            val maj = parts.getOrNull(1) ?: "V3"
            val ver = if (parts.size >= 3) parts.drop(2).joinToString(".") else "R6_2407"
            return Triple(maj, ver, fixedInner)
        }

        if (parts.size >= 3 && PRODUCT_LINE_INNER_PREFIX.containsKey(parts[0].lowercase())) {
            val seg1 = parts[1]
            return if (seg1.contains('V', ignoreCase = true)) {
                val maj = seg1
                val ver = parts.drop(2).joinToString(".")
                val majInner = formatInnerCodeDigits(maj, maxDigits = 2, padWidth = 2, fallback = 3)
                val verInner = formatInnerCodeDigits(ver, maxDigits = 6, padWidth = 6, fallback = 62407)
                Triple(maj, ver, "$basePrefix$majInner$verInner")
            } else {
                val maj = seg1
                val ver = parts.drop(2).joinToString(".")
                val majInner = formatInnerCodeDigits(maj, maxDigits = 2, padWidth = 2, fallback = 5)
                val verInner = formatInnerCodeDigits(ver, maxDigits = 6, padWidth = 6, fallback = 2507)
                Triple(maj, ver, "1$basePrefix$majInner$verInner")
            }
        }

        val stripped = cleanShow.removePrefix("$productLineCode.")
        return when {
            stripped.contains("R6_2407") -> Triple("V3", "R6_2407", "${basePrefix}03062407")
            stripped.contains("R5_2312") -> Triple("V3", "R5_2312", "${basePrefix}03052312")
            else -> {
                val sub = stripped.split(".")
                if (sub.size >= 2 && !sub[0].contains('V', ignoreCase = true) && sub[0].any { it.isDigit() }) {
                    val maj = sub[0]
                    val ver = sub.drop(1).joinToString(".")
                    val majInner = formatInnerCodeDigits(maj, maxDigits = 2, padWidth = 2, fallback = 5)
                    val verInner = formatInnerCodeDigits(ver, maxDigits = 6, padWidth = 6, fallback = 2507)
                    Triple(maj, ver, "1$basePrefix$majInner$verInner")
                } else {
                    Triple("V3", stripped.ifEmpty { "R6_2407" }, "${basePrefix}03062407")
                }
            }
        }
    }

    private fun formatInnerCodeDigits(raw: String, maxDigits: Int, padWidth: Int, fallback: Int): String {
        val digits = raw.filter { it.isDigit() }
        val num = if (digits.isEmpty()) fallback else digits.take(maxDigits).toIntOrNull() ?: fallback
        return num.toString().padStart(padWidth, '0')
    }

    /**
     * Generates or incrementally updates `disks/<discName>/setup/deploy/standard.xml` so every
     * custom-development (`c.*`) backend/application module has a valid `<deployment>` descriptor
     * when `iuap-ypr-ctl-v2` invokes `YPRUtils.getStandXmlByApp`.
     */
    @JvmStatic
    @JvmOverloads
    fun ensureStandardDeploymentXml(
        discDir: Path,
        moduleCodes: Collection<String>,
        showVersion: String? = null
    ): Path {
        val xmlPath = discDir.resolve(STANDARD_DEPLOY_XML_REL)
        Files.createDirectories(xmlPath.parent)
        val cleanModules = moduleCodes.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            .ifEmpty { listOf(discDir.fileName?.toString().orEmpty().ifEmpty { "app" }) }

        if (!xmlPath.isRegularFile()) {
            Files.writeString(xmlPath, renderStandardDeploymentXml(cleanModules, showVersion), StandardCharsets.UTF_8)
            return xmlPath
        }

        // Preserve existing customized <deployment> blocks; only append missing modules
        try {
            val raw = Files.readString(xmlPath, StandardCharsets.UTF_8)
            val factory = DocumentBuilderFactory.newInstance().apply {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            }
            val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(raw)))
            val root = doc.documentElement ?: return xmlPath
            val coveredModules = HashSet<String>()
            val moduleNodes = root.getElementsByTagName("module")
            for (i in 0 until moduleNodes.length) {
                val el = moduleNodes.item(i) as? Element ?: continue
                val name = el.getAttribute("name")?.trim().orEmpty()
                if (name.isNotEmpty()) coveredModules.add(name.lowercase())
            }
            val missing = cleanModules.filter { it.lowercase() !in coveredModules }
            if (missing.isEmpty()) {
                return xmlPath
            }
            val fragmentDoc = factory.newDocumentBuilder()
                .parse(InputSource(StringReader(renderStandardDeploymentXml(missing, showVersion))))
            val newDeployments = fragmentDoc.documentElement.getElementsByTagName("deployment")
            for (i in 0 until newDeployments.length) {
                val imported = doc.importNode(newDeployments.item(i), true)
                root.appendChild(imported)
            }
            val transformer = TransformerFactory.newInstance().newTransformer().apply {
                setOutputProperty(OutputKeys.ENCODING, "UTF-8")
                setOutputProperty(OutputKeys.INDENT, "yes")
            }
            val writer = StringWriter()
            transformer.transform(DOMSource(doc), StreamResult(writer))
            Files.writeString(xmlPath, writer.toString(), StandardCharsets.UTF_8)
        } catch (_: Exception) {
            // Keep user's existing file untouched if custom XML couldn't be parsed
        }
        return xmlPath
    }

    @JvmStatic
    @JvmOverloads
    fun renderStandardDeploymentXml(
        moduleCodes: Collection<String>,
        showVersion: String? = null
    ): String {
        val codes = moduleCodes.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val useLegacyJdk8 = showVersion != null && OLD_VERSION_MARKERS.any { showVersion.contains(it) }
        val baseImage = if (useLegacyJdk8) "java:8-jdk-alpine-Slim" else "java:jdk21-alpine"
        val startCmd = if (useLegacyJdk8) "java -jar \$CATALINA_OPTS \$JAVA_OPTS /app/yms.jar" else "/app/bin/server run"
        val healthPath = if (useLegacyJdk8) "/extend/healthycheck" else "/_yms/ready"
        return buildString {
            appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
            appendLine("<deployments>")
            for (code in codes) {
                appendLine("""    <deployment name="$code" description="$code">""")
                appendLine("        <baseImage>$baseImage</baseImage>")
                appendLine("        <cpus>2</cpus>")
                appendLine("        <mem>4096</mem>")
                appendLine("        <minCpus>1</minCpus>")
                appendLine("        <minMem>2048</minMem>")
                appendLine("        <cmd>$startCmd</cmd>")
                appendLine("        <healthChecks>")
                appendLine("            <protocol>TCP</protocol>")
                appendLine("            <path>$healthPath</path>")
                appendLine("            <gracePeriodSeconds>180</gracePeriodSeconds>")
                appendLine("            <intervalSeconds>20</intervalSeconds>")
                appendLine("            <port>8080</port>")
                appendLine("            <timeoutSeconds>20</timeoutSeconds>")
                appendLine("            <maxConsecutiveFailures>20</maxConsecutiveFailures>")
                appendLine("        </healthChecks>")
                appendLine("        <envs/>")
                appendLine("        <modules>")
                appendLine("""            <module name="$code" description="$code"/>""")
                appendLine("        </modules>")
                appendLine("        <ports>")
                appendLine("            <port>")
                appendLine("                <containerPort>8080</containerPort>")
                appendLine("                <hostPort>0</hostPort>")
                appendLine("                <protocol>tcp</protocol>")
                appendLine("                <outerPort>false</outerPort>")
                appendLine("                <accessMode>HTTP</accessMode>")
                appendLine("                <accessRange>OUTER</accessRange>")
                appendLine("            </port>")
                appendLine("        </ports>")
                appendLine("        <developerAppLogs>/data/logs/app/</developerAppLogs>")
                appendLine("    </deployment>")
            }
            appendLine("</deployments>")
        }
    }

    @JvmStatic
    fun listDiscNames(workspaceRoot: Path): List<String> {
        val disksRoot = workspaceRoot.resolve(DISKS_ROOT_DIR_NAME)
        if (!Files.exists(disksRoot, LinkOption.NOFOLLOW_LINKS) ||
            !Files.isDirectory(disksRoot, LinkOption.NOFOLLOW_LINKS) ||
            Files.isSymbolicLink(disksRoot)
        ) {
            return emptyList()
        }
        val realDisksRoot = runCatching { disksRoot.toRealPath() }.getOrNull() ?: return emptyList()
        return runCatching {
            Files.list(disksRoot).use { stream ->
                stream.filter { entry ->
                    val name = entry.fileName?.toString().orEmpty()
                    !name.startsWith(".") &&
                        BipSqlModuleScanner.isValidSinglePathSegment(name) &&
                        !Files.isSymbolicLink(entry) &&
                        Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) &&
                        runCatching { entry.toRealPath().parent == realDisksRoot }.getOrDefault(false)
                }
                    .map { it.fileName.toString() }
                    .sorted()
                    .toList()
            }
        }.getOrDefault(emptyList())
    }

    @JvmStatic
    fun sanitizeDiscName(rawName: String?): String {
        val replaced = rawName?.trim().orEmpty().replace(Regex("[^a-zA-Z0-9._-]"), "-").trim('-')
        if (replaced.isEmpty() || replaced == "." || replaced == ".." || !BipSqlModuleScanner.isValidSinglePathSegment(replaced)) {
            return ""
        }
        return replaced
    }

    @JvmStatic
    fun resolveSafeDiscDirectory(workspaceRoot: Path, discName: String): Path {
        val cleanName = discName.trim().ifEmpty { "default-disc" }
        if (!BipSqlModuleScanner.isValidSinglePathSegment(cleanName)) {
            throw IllegalArgumentException("非法的产品盘目录名称（禁止包含路径分隔符或 '..'）: '$discName'")
        }
        val normWorkspace = if (Files.exists(workspaceRoot, LinkOption.NOFOLLOW_LINKS)) {
            workspaceRoot.toRealPath()
        } else {
            workspaceRoot.toAbsolutePath().normalize()
        }
        val disksRoot = normWorkspace.resolve(DISKS_ROOT_DIR_NAME).normalize()
        if (Files.exists(disksRoot, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(disksRoot) || !Files.isDirectory(disksRoot, LinkOption.NOFOLLOW_LINKS)) {
                throw IllegalArgumentException("非法的 disks 目录（禁止使用符号链接或非目录文件）: '$disksRoot'")
            }
        }
        val realOrNormDisksRoot = if (Files.exists(disksRoot, LinkOption.NOFOLLOW_LINKS)) {
            disksRoot.toRealPath()
        } else {
            disksRoot
        }
        val resolved = realOrNormDisksRoot.resolve(cleanName).normalize()
        if (resolved.parent != realOrNormDisksRoot) {
            throw IllegalArgumentException("产品盘路径越出 disks/ 目录: '$discName'")
        }
        if (Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(resolved) || !Files.isDirectory(resolved, LinkOption.NOFOLLOW_LINKS)) {
                throw IllegalArgumentException("产品盘目录禁止为符号链接或普通文件: '$discName'")
            }
            val realResolved = resolved.toRealPath()
            if (realResolved.parent != realOrNormDisksRoot) {
                throw IllegalArgumentException("产品盘真实路径越出 disks/ 目录: '$discName'")
            }
        }
        return resolved
    }

    /**
     * Loads an existing disc configuration if [discName] exists under `disks/`, or previews
     * legacy root `disk/application.properties` / [defaultConfigSupplier] in memory WITHOUT
     * creating any directories or files on disk.
     */
    @JvmStatic
    fun previewDiscConfig(
        workspaceRoot: Path,
        discName: String,
        defaultConfigSupplier: (() -> YprProductConfig)? = null
    ): YprProductConfig {
        val cleanName = discName.trim().ifEmpty { "default-disc" }
        val discDir = resolveSafeDiscDirectory(workspaceRoot, cleanName)
        if (discDir.isDirectory()) {
            return loadDiscConfig(discDir)
        }
        val legacyRootDisk = workspaceRoot.resolve(LEGACY_DISK_APP_PROPERTIES_REL)
        if (legacyRootDisk.isRegularFile()) {
            val migrated = migrateFromProperties(Files.readString(legacyRootDisk, StandardCharsets.UTF_8))
            return alignLegacyDiskPropertiesWithWorkspacePoms(migrated, workspaceRoot)
        }
        return defaultConfigSupplier?.invoke() ?: createPresetDiscConfig(cleanName, workspaceRoot.fileName?.toString())
    }

    @JvmStatic
    @JvmOverloads
    fun ensureDiscLayout(
        workspaceRoot: Path,
        discName: String,
        defaultConfigSupplier: (() -> YprProductConfig)? = null,
        secretPersister: ((String, String) -> Boolean)? = null
    ): Path {
        val cleanName = discName.trim().ifEmpty { "default-disc" }
        val discDir = resolveSafeDiscDirectory(workspaceRoot, cleanName)
        Files.createDirectories(discDir.resolve("package"))
        Files.createDirectories(discDir.resolve("scripts"))
        Files.createDirectories(discDir.resolve("products"))
        Files.createDirectories(discDir.resolve("output"))
        Files.createDirectories(discDir.resolve("setup/deploy"))

        val yamlPath = discDir.resolve(PRODUCT_YAML_FILE_NAME)
        if (!yamlPath.isRegularFile()) {
            val legacyInDisc = discDir.resolve(LEGACY_PROPERTIES_FILE_NAME)
            val appPropsInDisc = discDir.resolve(LEGACY_APP_PROPERTIES_FILE_NAME)
            val legacyRootDisk = workspaceRoot.resolve(LEGACY_DISK_APP_PROPERTIES_REL)
            var migratedSourcePropsFile: Path? = null
            val initialConfig = when {
                legacyInDisc.isRegularFile() -> {
                    migratedSourcePropsFile = legacyInDisc
                    migrateFromProperties(Files.readString(legacyInDisc, StandardCharsets.UTF_8))
                }
                appPropsInDisc.isRegularFile() -> {
                    migratedSourcePropsFile = appPropsInDisc
                    migrateFromProperties(Files.readString(appPropsInDisc, StandardCharsets.UTF_8))
                }
                legacyRootDisk.isRegularFile() -> {
                    migratedSourcePropsFile = legacyRootDisk
                    val migrated = migrateFromProperties(Files.readString(legacyRootDisk, StandardCharsets.UTF_8))
                    alignLegacyDiskPropertiesWithWorkspacePoms(migrated, workspaceRoot)
                }
                else ->
                    defaultConfigSupplier?.invoke() ?: createPresetDiscConfig(cleanName, workspaceRoot.fileName?.toString())
            }
            val migratedAk = initialConfig.ymsConfig.ymsConsoleAccessKey.trim()
            val migratedSk = initialConfig.ymsConfig.ymsConsoleAccessSecret.trim()
            var migratedAndPersisted = false
            if (migratedSk.isNotEmpty() && secretPersister != null) {
                if (secretPersister.invoke(migratedAk, migratedSk)) {
                    migratedAndPersisted = true
                    migratedSourcePropsFile?.let { scrubPlaintextSecretsInPropertiesFile(it) }
                }
            }
            val preserveExistingAppPropsOnFailure =
                migratedSk.isNotEmpty() && !migratedAndPersisted && migratedSourcePropsFile == appPropsInDisc
            if (preserveExistingAppPropsOnFailure) {
                Files.writeString(yamlPath, toYaml(initialConfig, includeSecrets = false), StandardCharsets.UTF_8)
            } else {
                saveDiscConfig(discDir, initialConfig)
            }
        }
        if (secretPersister != null) {
            migrateAndScrubAllPlaintextSecrets(discDir, secretPersister)
        }
        val legacyRootStdXml = workspaceRoot.resolve(LEGACY_DISK_STANDARD_XML_REL)
        val targetStdXml = discDir.resolve(STANDARD_DEPLOY_XML_REL)
        if (!targetStdXml.isRegularFile() && legacyRootStdXml.isRegularFile()) {
            Files.copy(legacyRootStdXml, targetStdXml, StandardCopyOption.REPLACE_EXISTING)
        }
        val currentCfg = loadDiscConfig(discDir)
        val appCodes = currentCfg.dependencies.map { it.code }.ifEmpty { listOf(currentCfg.code.ifBlank { cleanName }) }
        ensureStandardDeploymentXml(discDir, appCodes, currentCfg.showVersion)
        return discDir
    }

    /**
     * Detects the actual YonBIP Flagship platform generation (`V5_2507` vs `V6_2605`) from root backend `pom.xml`
     * files (`yonbip-eco-parent` major version or `<yms.version>` property).
     * Returns `null` when no V5/V6 POM marker is present (preserving R6 or custom versions).
     */
    @JvmStatic
    fun detectWorkspacePlatformGenerationFromPoms(workspaceRoot: Path): YprPlatformGeneration? {
        if (!workspaceRoot.exists() || !workspaceRoot.isDirectory()) return null
        val rootPoms = BipMavenSettingsService.discoverRootPomFiles(workspaceRoot)
        for (pom in rootPoms) {
            val content = runCatching { Files.readString(pom, StandardCharsets.UTF_8) }.getOrNull() ?: continue
            val ecoMajor = ECO_PARENT_MAJOR_REGEX.find(content)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val ymsMajor = YMS_MAJOR_PROP_REGEX.find(content)?.groupValues?.getOrNull(1)?.toIntOrNull()
            when {
                (ecoMajor != null && ecoMajor >= 6) || (ymsMajor != null && ymsMajor >= 26) ->
                    return YprPlatformGeneration.V6_2605
                ecoMajor == 5 || ymsMajor == 25 ->
                    return YprPlatformGeneration.V5_2507
            }
        }
        return null
    }

    private fun alignLegacyDiskPropertiesWithWorkspacePoms(
        migrated: YprProductConfig,
        workspaceRoot: Path
    ): YprProductConfig {
        // YonBuilder V5/V6 project scaffolds often ship a stale `disk/application.properties` template hardcoded
        // to `majorVersion=V3` & `version=R6_2407`. Cross-check backend POMs so V5/V6 workspaces aren't mislabeled R6.
        if (!migrated.showVersion.contains("R6_2407")) {
            return migrated
        }
        val pomGeneration = detectWorkspacePlatformGenerationFromPoms(workspaceRoot) ?: return migrated
        val linePreset = YprProductLinePreset.fromCode(migrated.productLineCode, fallbackFromDiscCode = migrated.code)
        applyPresetToConfig(migrated, pomGeneration, linePreset)
        return migrated
    }

    @JvmStatic
    fun createPresetDiscConfig(discName: String, projectNameHint: String? = null): YprProductConfig {
        val line = YprProductLinePreset.fromCode(null, fallbackFromDiscCode = discName)
        val gen = YprPlatformGeneration.guessDefaultForProjectName(projectNameHint ?: discName)
        return YprProductConfig(
            code = discName,
            name = discName,
            description = discName,
            showVersion = gen.buildShowVersion(line.code),
            productLineCode = line.code,
            productLine = line.lineName,
            domainCloud = line.domainCloud,
            domainCloudName = line.domainCloudName,
            domain = line.domain,
            domainName = line.domainName,
            needMultilang = gen.defaultNeedMultilang
        )
    }

    @JvmStatic
    fun loadDiscConfig(discDir: Path): YprProductConfig {
        val yamlPath = discDir.resolve(PRODUCT_YAML_FILE_NAME)
        if (yamlPath.isRegularFile()) {
            return fromYaml(Files.readString(yamlPath, StandardCharsets.UTF_8))
        }
        val legacyProps = discDir.resolve(LEGACY_PROPERTIES_FILE_NAME)
        if (legacyProps.isRegularFile()) {
            return migrateFromProperties(Files.readString(legacyProps, StandardCharsets.UTF_8))
        }
        val appProps = discDir.resolve(LEGACY_APP_PROPERTIES_FILE_NAME)
        if (appProps.isRegularFile()) {
            return migrateFromProperties(Files.readString(appProps, StandardCharsets.UTF_8))
        }
        val fallbackName = discDir.fileName?.toString().orEmpty()
        return createPresetDiscConfig(fallbackName)
    }

    @JvmStatic
    @JvmOverloads
    fun saveDiscConfig(
        discDir: Path,
        config: YprProductConfig,
        includeSecrets: Boolean = false,
        secretPersister: ((String, String) -> Boolean)? = null
    ): Path {
        Files.createDirectories(discDir)
        if (!includeSecrets && secretPersister != null) {
            migrateAndScrubAllPlaintextSecrets(discDir, secretPersister)
        }
        val yamlPath = discDir.resolve(PRODUCT_YAML_FILE_NAME)
        val unmigratedYamlSecret = if (!includeSecrets && secretPersister != null && yamlPath.isRegularFile()) {
            runCatching {
                fromYaml(Files.readString(yamlPath, StandardCharsets.UTF_8)).ymsConfig.ymsConsoleAccessSecret.trim()
            }.getOrNull().orEmpty()
        } else {
            ""
        }
        val yamlToRender = if (unmigratedYamlSecret.isNotEmpty()) {
            val copy = config.deepCopy()
            copy.ymsConfig.ymsConsoleAccessSecret = unmigratedYamlSecret
            toYaml(copy, includeSecrets = true)
        } else {
            toYaml(config, includeSecrets = includeSecrets)
        }
        Files.writeString(yamlPath, yamlToRender, StandardCharsets.UTF_8)

        val localYmsJson = discDir.resolve(LOCAL_YMS_JSON_REL).takeIf { it.isRegularFile() }
        val appPropsPath = discDir.resolve(LEGACY_APP_PROPERTIES_FILE_NAME)
        val unmigratedAppPropsCreds = if (!includeSecrets && appPropsPath.isRegularFile()) {
            extractExistingPropertiesCredentialPair(appPropsPath)
        } else {
            null
        }
        val renderedProps = buildString {
            append(toLegacyApplicationProperties(config, localYmsJson, includeSecrets = includeSecrets))
            if (unmigratedAppPropsCreds != null && (localYmsJson == null || config.ymsConfig.ymsConsoleUrl.isBlank())) {
                val (preservedAk, preservedSk) = unmigratedAppPropsCreds
                val effectiveAk = config.ymsConfig.ymsConsoleAccessKey.trim().ifEmpty { preservedAk }
                if (effectiveAk.isNotEmpty()) {
                    appendLine("yms.console.accessKey=$effectiveAk")
                }
                appendLine("yms.console.accessSecret=$preservedSk")
            }
        }.let { rawProps ->
            if (unmigratedAppPropsCreds != null && localYmsJson != null && config.ymsConfig.ymsConsoleUrl.isNotBlank()) {
                rawProps.replace(
                    "\nyms.console.accessSecret=\n",
                    "\nyms.console.accessSecret=${unmigratedAppPropsCreds.second}\n"
                )
            } else {
                rawProps
            }
        }
        Files.writeString(appPropsPath, renderedProps, StandardCharsets.UTF_8)
        return yamlPath
    }

    @JvmStatic
    fun findAnyUnmigratedPlaintextSecret(discDir: Path, accessKeyHint: String = ""): String {
        if (!discDir.isDirectory()) return ""
        val hint = accessKeyHint.trim()
        val yamlPath = discDir.resolve(PRODUCT_YAML_FILE_NAME)
        if (yamlPath.isRegularFile()) {
            val yamlCfg = runCatching { fromYaml(Files.readString(yamlPath, StandardCharsets.UTF_8)) }.getOrNull()
            val yamlSk = yamlCfg?.ymsConfig?.ymsConsoleAccessSecret?.trim().orEmpty()
            val yamlAk = yamlCfg?.ymsConfig?.ymsConsoleAccessKey?.trim().orEmpty()
            if (yamlSk.isNotEmpty() && (hint.isEmpty() || yamlAk.isEmpty() || yamlAk == hint)) {
                return yamlSk
            }
        }
        for (fileName in listOf(LEGACY_PROPERTIES_FILE_NAME, LEGACY_APP_PROPERTIES_FILE_NAME)) {
            val pair = extractExistingPropertiesCredentialPair(discDir.resolve(fileName)) ?: continue
            if (hint.isEmpty() || pair.first.isEmpty() || pair.first == hint) {
                return pair.second
            }
        }
        return ""
    }

    private fun extractExistingPropertiesCredentialPair(propsPath: Path): Pair<String, String>? {
        if (!propsPath.isRegularFile()) return null
        val rawText = runCatching { Files.readString(propsPath, StandardCharsets.UTF_8) }.getOrNull() ?: return null
        val props = Properties()
        if (runCatching { props.load(StringReader(rawText)) }.isFailure) return null
        val sk = SECRET_PROPERTY_KEYS
            .firstNotNullOfOrNull { key -> props.getProperty(key)?.trim()?.takeIf { it.isNotEmpty() } }
            ?: return null
        val ak = ACCESS_KEY_PROPERTY_KEYS
            .firstNotNullOfOrNull { key -> props.getProperty(key)?.trim()?.takeIf { it.isNotEmpty() } }
            .orEmpty()
        return ak to sk
    }

    private val SECRET_PROPERTY_KEYS = setOf(
        "ymsConfig.ymsConsoleAccessSecret",
        "yms.console.accessSecret",
        "ymsConsoleAccessSecret"
    )
    private val ACCESS_KEY_PROPERTY_KEYS = listOf(
        "ymsConfig.ymsConsoleAccessKey",
        "yms.console.accessKey",
        "ymsConsoleAccessKey"
    )

    /**
     * Scans `product.yaml` (highest priority), `product.properties`, and `application.properties` (lowest priority)
     * inside [discDir] (plus optional [legacyRootDiskProps] when provided).
     *
     * Priority rules:
     * 1. When multiple files define secrets for the same `accessKey`, ONLY the highest-priority file's secret wins
     *    (matching [loadDiscConfig] precedence: `product.yaml > product.properties > application.properties`), preventing
     *    stale `.properties` secrets from overwriting a newer secret in `product.yaml`.
     * 2. If `product.yaml` already exists with an empty secret (`''`) while a lower-priority `.properties` file still has
     *    a residual secret, [authoritativeSecretPersister] receives `isAuthoritativeSource = false` so existing
     *    `PasswordSafe` secrets are not clobbered by stale residual `.properties` values.
     * 3. Every `.properties` scrub is re-parsed via [Properties.load] before and after writing (handling escaped keys like
     *    `yms\.console\.accessSecret` and multi-line logical continuations) so success is only reported when zero secrets remain.
     */
    @JvmStatic
    @JvmOverloads
    fun migrateAndScrubAllPlaintextSecrets(
        discDir: Path,
        secretPersister: ((String, String) -> Boolean)? = null
    ): List<Pair<String, String>> =
        migrateAndScrubAllPlaintextSecretsWithSourcePriority(
            discDir = discDir,
            legacyRootDiskProps = null,
            authoritativeSecretPersister = secretPersister?.let { fn -> { ak, sk, _ -> fn(ak, sk) } }
        )

    @JvmStatic
    fun migrateAndScrubAllPlaintextSecretsWithSourcePriority(
        discDir: Path,
        legacyRootDiskProps: Path? = null,
        authoritativeSecretPersister: ((accessKey: String, accessSecret: String, isAuthoritative: Boolean) -> Boolean)? = null
    ): List<Pair<String, String>> {
        if (!discDir.isDirectory() && (legacyRootDiskProps == null || !legacyRootDiskProps.isRegularFile())) {
            return emptyList()
        }

        data class DiscoveredSecretEntry(
            val sourcePath: Path,
            val isYaml: Boolean,
            val yamlConfig: YprProductConfig?,
            val accessKey: String,
            val secretsInFile: List<String>,
            val isHighestExistingConfigSource: Boolean
        )

        val entries = ArrayList<DiscoveredSecretEntry>()
        var fallbackAk = ""
        var highestExistingSeen = false

        val yamlPath = discDir.resolve(PRODUCT_YAML_FILE_NAME)
        if (yamlPath.isRegularFile()) {
            val yamlCfg = runCatching { fromYaml(Files.readString(yamlPath, StandardCharsets.UTF_8)) }.getOrNull()
            if (yamlCfg != null) {
                highestExistingSeen = true
                fallbackAk = yamlCfg.ymsConfig.ymsConsoleAccessKey.trim()
                val yamlSk = yamlCfg.ymsConfig.ymsConsoleAccessSecret.trim()
                if (yamlSk.isNotEmpty()) {
                    entries.add(
                        DiscoveredSecretEntry(
                            sourcePath = yamlPath,
                            isYaml = true,
                            yamlConfig = yamlCfg,
                            accessKey = fallbackAk,
                            secretsInFile = listOf(yamlSk),
                            isHighestExistingConfigSource = true
                        )
                    )
                }
            }
        }

        // Order strictly matches loadDiscConfig precedence: product.properties > application.properties > disk/application.properties
        val propCandidates = buildList<Path> {
            if (discDir.isDirectory()) {
                add(discDir.resolve(LEGACY_PROPERTIES_FILE_NAME))
                add(discDir.resolve(LEGACY_APP_PROPERTIES_FILE_NAME))
            }
            if (legacyRootDiskProps != null) {
                add(legacyRootDiskProps)
            }
        }

        for (propsPath in propCandidates) {
            if (!propsPath.isRegularFile()) continue
            val rawText = runCatching { Files.readString(propsPath, StandardCharsets.UTF_8) }.getOrNull() ?: continue
            val props = Properties()
            if (runCatching { props.load(StringReader(rawText)) }.isFailure) continue

            val isAuthoritative = !highestExistingSeen
            highestExistingSeen = true

            val propAk = ACCESS_KEY_PROPERTY_KEYS
                .firstNotNullOfOrNull { key -> props.getProperty(key)?.trim()?.takeIf { it.isNotEmpty() } }
                .orEmpty()
                .ifEmpty { fallbackAk }
            if (fallbackAk.isEmpty() && propAk.isNotEmpty()) {
                fallbackAk = propAk
            }

            val foundSecrets = SECRET_PROPERTY_KEYS
                .mapNotNull { key -> props.getProperty(key)?.trim()?.takeIf { it.isNotEmpty() } }
                .distinct()
            if (foundSecrets.isNotEmpty()) {
                entries.add(
                    DiscoveredSecretEntry(
                        sourcePath = propsPath,
                        isYaml = false,
                        yamlConfig = null,
                        accessKey = propAk,
                        secretsInFile = foundSecrets,
                        isHighestExistingConfigSource = isAuthoritative
                    )
                )
            }
        }

        if (entries.isEmpty()) return emptyList()

        // Resolve the single winning secret per accessKey strictly by highest-priority config source
        val winningByAk = LinkedHashMap<String, Pair<String, Boolean>>()
        for (entry in entries) {
            if (entry.accessKey !in winningByAk) {
                winningByAk[entry.accessKey] = entry.secretsInFile.first() to entry.isHighestExistingConfigSource
            }
        }

        val persistedSuccessByAk = HashMap<String, Boolean>()
        val migratedOut = ArrayList<Pair<String, String>>()
        for ((ak, pair) in winningByAk) {
            val (winningSk, isAuth) = pair
            val ok = authoritativeSecretPersister?.invoke(ak, winningSk, isAuth) ?: true
            persistedSuccessByAk[ak] = ok
            if (ok) {
                migratedOut.add(ak to winningSk)
            }
        }

        // Scrub each file ONLY if its accessKey's winning secret was safely persisted!
        for (entry in entries) {
            if (persistedSuccessByAk[entry.accessKey] != true) continue
            if (entry.isYaml && entry.yamlConfig != null) {
                entry.yamlConfig.ymsConfig.ymsConsoleAccessSecret = ""
                Files.writeString(entry.sourcePath, toYaml(entry.yamlConfig, includeSecrets = false), StandardCharsets.UTF_8)
            } else {
                scrubPlaintextSecretsInPropertiesFile(entry.sourcePath)
            }
        }

        return migratedOut
    }

    @JvmStatic
    fun extractAndScrubPlaintextSecret(discDir: Path): Pair<String, String>? =
        migrateAndScrubAllPlaintextSecrets(discDir, null).firstOrNull()

    @JvmStatic
    fun scrubPlaintextSecretsInPropertiesFile(propsPath: Path): Boolean {
        if (!propsPath.isRegularFile()) return true
        val rawText = runCatching { Files.readString(propsPath, StandardCharsets.UTF_8) }.getOrNull() ?: return false
        val candidateText = scrubSecretLinesFromPropertiesText(rawText)
        if (!hasAnySecretInPropertiesText(candidateText)) {
            Files.writeString(propsPath, candidateText, StandardCharsets.UTF_8)
            val verifyOnDisk = runCatching { Files.readString(propsPath, StandardCharsets.UTF_8) }.getOrNull() ?: return false
            return !hasAnySecretInPropertiesText(verifyOnDisk)
        }
        // Fallback for exotic Java Properties encodings (e.g. \u002e unicode-escaped key names): rewrite normalized Properties
        val props = Properties()
        if (runCatching { props.load(StringReader(rawText)) }.isFailure) return false
        for (secretKey in SECRET_PROPERTY_KEYS) {
            if (props.containsKey(secretKey)) {
                props.setProperty(secretKey, "")
            }
        }
        val writer = StringWriter()
        props.store(writer, null)
        val fallbackText = writer.toString()
        if (hasAnySecretInPropertiesText(fallbackText)) return false
        Files.writeString(propsPath, fallbackText, StandardCharsets.UTF_8)
        val verifyOnDisk = runCatching { Files.readString(propsPath, StandardCharsets.UTF_8) }.getOrNull() ?: return false
        return !hasAnySecretInPropertiesText(verifyOnDisk)
    }

    internal fun hasAnySecretInPropertiesText(rawText: String): Boolean {
        val props = Properties()
        if (runCatching { props.load(StringReader(rawText)) }.isFailure) return true
        return SECRET_PROPERTY_KEYS.any { key -> !props.getProperty(key)?.trim().isNullOrEmpty() }
    }

    /**
     * Groups physical lines into logical Java `.properties` lines (respecting trailing unescaped `\` continuations on
     * BOTH keys and values), parses each logical line with [Properties.load] to decode any escaped key characters
     * (such as `yms\.console\.accessSecret` or `\u002e`), and replaces any entry in [SECRET_PROPERTY_KEYS] with `<key>=`.
     */
    internal fun scrubSecretLinesFromPropertiesText(rawText: String): String {
        val lineBreak = if (rawText.contains("\r\n")) "\r\n" else "\n"
        val lines = rawText.split(Regex("\r?\n"))
        val scrubbed = ArrayList<String>(lines.size)
        var idx = 0
        while (idx < lines.size) {
            val firstLine = lines[idx]
            val trimmedFirst = firstLine.trimStart()
            if (trimmedFirst.isEmpty() || trimmedFirst.startsWith("#") || trimmedFirst.startsWith("!")) {
                scrubbed.add(firstLine)
                idx++
                continue
            }
            var endIdx = idx
            while (endIdx < lines.size - 1 && isUnescapedTrailingBackslash(lines[endIdx])) {
                endIdx++
            }
            val logicalBlock = lines.subList(idx, endIdx + 1).joinToString("\n")
            val singleProps = Properties()
            val matchedSecretKey = if (runCatching { singleProps.load(StringReader(logicalBlock)) }.isSuccess) {
                singleProps.stringPropertyNames().firstOrNull { it in SECRET_PROPERTY_KEYS }
            } else {
                null
            }
            if (matchedSecretKey != null) {
                val indent = firstLine.substring(0, firstLine.length - trimmedFirst.length)
                scrubbed.add("$indent$matchedSecretKey=")
            } else {
                for (k in idx..endIdx) {
                    scrubbed.add(lines[k])
                }
            }
            idx = endIdx + 1
        }
        return scrubbed.joinToString(lineBreak)
    }

    private fun isUnescapedTrailingBackslash(line: String): Boolean {
        var count = 0
        for (i in line.length - 1 downTo 0) {
            if (line[i] == '\\') count++ else break
        }
        return count % 2 == 1
    }

    @JvmStatic
    @JvmOverloads
    fun mergeSelectedModulesIntoDependencies(
        config: YprProductConfig,
        selectedModuleCodes: Collection<String>,
        knownWorkspaceModuleCodes: Collection<String> = emptyList()
    ) {
        val existingByCode = config.dependencies.associateBy { it.code }.toMutableMap()
        val knownWorkspaceSet = knownWorkspaceModuleCodes.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val updated = mutableListOf<YprDependencyItem>()
        var idx = 0
        for (code in selectedModuleCodes.map { it.trim() }.filter { it.isNotEmpty() }.distinct()) {
            val prev = existingByCode.remove(code)
            if (prev != null) {
                prev.installFlag = true
                prev.orderBy = idx
                updated.add(prev)
            } else {
                updated.add(
                    YprDependencyItem(
                        code = code,
                        name = code,
                        type = "APPLICATION",
                        productLine = config.productLineCode.ifBlank { "c" },
                        productLineName = config.productLine.ifBlank { "客开产品" },
                        domain = config.domainCloud.ifBlank { "udm-domain" },
                        domainName = config.domainCloudName.ifBlank { "客开领域" },
                        subDomain = config.domain.ifBlank { "udm" },
                        subDomainName = config.domainName.ifBlank { "客开产品" },
                        orderBy = idx,
                        installFlag = true
                    )
                )
            }
            idx++
        }
        for (remaining in existingByCode.values) {
            if (knownWorkspaceSet.isEmpty() || remaining.code in knownWorkspaceSet) {
                remaining.installFlag = false
            }
            remaining.orderBy = idx++
            updated.add(remaining)
        }
        config.dependencies = updated
    }

    private fun Map<String, Any?>.str(key: String): String =
        this[key]?.toString()?.trim().orEmpty()

    private fun Map<String, Any?>.intVal(key: String, defaultVal: Int): Int =
        when (val v = this[key]) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull() ?: defaultVal
            else -> defaultVal
        }

    private fun Map<String, Any?>.boolVal(key: String, defaultVal: Boolean): Boolean =
        when (val v = this[key]) {
            is Boolean -> v
            is String -> v.trim().toBooleanStrictOrNull() ?: defaultVal
            else -> defaultVal
        }
}
