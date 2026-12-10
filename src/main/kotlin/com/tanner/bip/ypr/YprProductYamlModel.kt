package com.tanner.bip.ypr

import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.io.StringReader
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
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
    const val LEGACY_DISK_APP_PROPERTIES_REL: String = "disk/application.properties"
    const val STANDARD_DEPLOY_XML_REL: String = "setup/deploy/standard.xml"

    private val OLD_VERSION_MARKERS = listOf(
        "R2_2302", "R1_2212", "R5_2312", "R1_2211",
        "R1_2205", "R1_2207", "R1_2208", "R1_2209", "R1_22011", "YonBIP202"
    )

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
    )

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
    )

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
    fun toYaml(config: YprProductConfig): String {
        val root = LinkedHashMap<String, Any>()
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

        val ymsMap = LinkedHashMap<String, Any>()
        ymsMap["ymsConsoleUrl"] = config.ymsConfig.ymsConsoleUrl
        ymsMap["ymsConsoleEnv"] = config.ymsConfig.ymsConsoleEnv.ifBlank { "dev" }
        ymsMap["ymsConsoleAccessKey"] = config.ymsConfig.ymsConsoleAccessKey
        ymsMap["ymsConsoleAccessSecret"] = config.ymsConfig.ymsConsoleAccessSecret
        ymsMap["ymsConsoleTenantId"] = config.ymsConfig.ymsConsoleTenantId
        if (config.ymsConfig.authenticationMethod.isNotBlank()) {
            ymsMap["authenticationMethod"] = config.ymsConfig.authenticationMethod.uppercase()
        }
        root["ymsConfig"] = ymsMap

        val depsList = config.dependencies.mapIndexed { idx, dep ->
            LinkedHashMap<String, Any>().apply {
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
            }
        }
        root["dependencies"] = depsList

        val options = DumperOptions().apply {
            defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
            indent = 2
            indicatorIndent = 0
            isPrettyFlow = true
            width = 120
        }
        return Yaml(options).dump(root)
    }

    @JvmStatic
    @Suppress("UNCHECKED_CAST")
    fun fromYaml(yamlContent: String): YprProductConfig {
        if (yamlContent.isBlank()) {
            return YprProductConfig()
        }
        val yaml = Yaml(SafeConstructor(LoaderOptions()))
        val map = (yaml.load<Any>(yamlContent) as? Map<String, Any?>) ?: return YprProductConfig()

        val ymsRaw = map["ymsConfig"] as? Map<String, Any?> ?: emptyMap()
        val ymsConfig = YprYmsConfig(
            ymsConsoleUrl = ymsRaw.str("ymsConsoleUrl"),
            ymsConsoleEnv = ymsRaw.str("ymsConsoleEnv").ifBlank { "dev" },
            ymsConsoleAccessKey = ymsRaw.str("ymsConsoleAccessKey"),
            ymsConsoleAccessSecret = ymsRaw.str("ymsConsoleAccessSecret"),
            ymsConsoleTenantId = ymsRaw.str("ymsConsoleTenantId"),
            authenticationMethod = ymsRaw.str("authenticationMethod").ifBlank { "AKAS" }
        )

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
                )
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
        )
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
        val linePreset = YprProductLinePreset.fromCode(
            prop("productLineCode", "product.productLineCode"),
            fallbackFromDiscCode = code
        )
        val rawVer = prop("showVersion", "product.showVersion", "version")
        val normalizedVer = when {
            rawVer.isBlank() -> "${linePreset.code}.5.0.2507"
            rawVer.startsWith("YonBIP2") || rawVer.count { it == '.' } >= 2 -> rawVer
            else -> "${linePreset.code}.$rawVer"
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
                productLineName = linePreset.lineName,
                domain = linePreset.domainCloud,
                domainName = linePreset.domainCloudName,
                subDomain = linePreset.domain,
                subDomainName = linePreset.domainName,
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
            productLine = prop("productLine", "product.productLine").ifBlank { linePreset.lineName },
            domainCloud = prop("domainCloud", "product.domainCloud").ifBlank { linePreset.domainCloud },
            domainCloudName = prop("domainCloudName", "product.domainCloudName").ifBlank { linePreset.domainCloudName },
            domain = prop("domain", "product.domain").ifBlank { linePreset.domain },
            domainName = prop("domainName", "product.domainName").ifBlank { linePreset.domainName },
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
     * Generates or incrementally updates `disks/<discName>/setup/deploy/standard.xml` so every
     * custom-development (`c.*`) backend/application module has a valid `<deployment>` descriptor
     * when `iuap-ypr-ctl-v2` invokes `YPRUtils.getStandXmlByApp`.
     */
    @JvmStatic
    fun ensureStandardDeploymentXml(
        discDir: Path,
        moduleCodes: Collection<String>
    ): Path {
        val xmlPath = discDir.resolve(STANDARD_DEPLOY_XML_REL)
        Files.createDirectories(xmlPath.parent)
        val cleanModules = moduleCodes.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            .ifEmpty { listOf(discDir.fileName?.toString().orEmpty().ifEmpty { "app" }) }

        if (!xmlPath.isRegularFile()) {
            Files.writeString(xmlPath, renderStandardDeploymentXml(cleanModules), StandardCharsets.UTF_8)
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
                .parse(InputSource(StringReader(renderStandardDeploymentXml(missing))))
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
    fun renderStandardDeploymentXml(moduleCodes: Collection<String>): String {
        val codes = moduleCodes.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return buildString {
            appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
            appendLine("<deployments>")
            for (code in codes) {
                appendLine("""    <deployment name="$code" description="$code">""")
                appendLine("        <baseImage>java:8-jdk-alpine-Slim</baseImage>")
                appendLine("        <cpus>2</cpus>")
                appendLine("        <mem>8192</mem>")
                appendLine("        <minCpus>1</minCpus>")
                appendLine("        <minMem>2048</minMem>")
                appendLine("        <cmd>java -jar \$CATALINA_OPTS \$JAVA_OPTS /app/yms.jar</cmd>")
                appendLine("        <healthChecks>")
                appendLine("            <protocol>TCP</protocol>")
                appendLine("            <path>/extend/healthycheck</path>")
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
        if (!disksRoot.exists() || !disksRoot.isDirectory()) {
            return emptyList()
        }
        return runCatching {
            Files.list(disksRoot).use { stream ->
                stream.filter { it.isDirectory() && !it.fileName.toString().startsWith(".") }
                    .map { it.fileName.toString() }
                    .sorted()
                    .toList()
            }
        }.getOrDefault(emptyList())
    }

    @JvmStatic
    fun ensureDiscLayout(
        workspaceRoot: Path,
        discName: String,
        defaultConfigSupplier: (() -> YprProductConfig)? = null
    ): Path {
        val cleanName = discName.trim().ifEmpty { "default-disc" }
        val discDir = workspaceRoot.resolve(DISKS_ROOT_DIR_NAME).resolve(cleanName)
        Files.createDirectories(discDir.resolve("package"))
        Files.createDirectories(discDir.resolve("scripts"))
        Files.createDirectories(discDir.resolve("products"))
        Files.createDirectories(discDir.resolve("output"))
        Files.createDirectories(discDir.resolve("setup/deploy"))

        val yamlPath = discDir.resolve(PRODUCT_YAML_FILE_NAME)
        if (!yamlPath.isRegularFile()) {
            val legacyInDisc = discDir.resolve(LEGACY_PROPERTIES_FILE_NAME)
            val legacyRootDisk = workspaceRoot.resolve(LEGACY_DISK_APP_PROPERTIES_REL)
            val initialConfig = when {
                legacyInDisc.isRegularFile() ->
                    migrateFromProperties(Files.readString(legacyInDisc, StandardCharsets.UTF_8))
                legacyRootDisk.isRegularFile() ->
                    migrateFromProperties(Files.readString(legacyRootDisk, StandardCharsets.UTF_8))
                else ->
                    defaultConfigSupplier?.invoke() ?: createPresetDiscConfig(cleanName, workspaceRoot.fileName?.toString())
            }
            saveDiscConfig(discDir, initialConfig)
        }
        val currentCfg = loadDiscConfig(discDir)
        val appCodes = currentCfg.dependencies.map { it.code }.ifEmpty { listOf(currentCfg.code.ifBlank { cleanName }) }
        ensureStandardDeploymentXml(discDir, appCodes)
        return discDir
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
        val fallbackName = discDir.fileName?.toString().orEmpty()
        return createPresetDiscConfig(fallbackName)
    }

    @JvmStatic
    fun saveDiscConfig(discDir: Path, config: YprProductConfig): Path {
        Files.createDirectories(discDir)
        val yamlPath = discDir.resolve(PRODUCT_YAML_FILE_NAME)
        Files.writeString(yamlPath, toYaml(config), StandardCharsets.UTF_8)
        return yamlPath
    }

    @JvmStatic
    fun mergeSelectedModulesIntoDependencies(
        config: YprProductConfig,
        selectedModuleCodes: Collection<String>
    ) {
        val existingByCode = config.dependencies.associateBy { it.code }.toMutableMap()
        val updated = mutableListOf<YprDependencyItem>()
        var idx = 0
        for (code in selectedModuleCodes.map { it.trim() }.filter { it.isNotEmpty() }.distinct()) {
            val prev = existingByCode.remove(code)
            if (prev != null) {
                prev.installFlag = true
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
