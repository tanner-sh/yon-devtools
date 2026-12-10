package com.tanner.bip.ypr

import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * Data model, SnakeYAML 2.x serializer/deserializer, workspace `disks/<discName>/` layout manager,
 * and legacy `product.properties` -> `product.yaml` migrator for YonBIP Flagship YPR discs.
 */
object YprProductYamlModel {

    const val DISKS_ROOT_DIR_NAME: String = "disks"
    const val PRODUCT_YAML_FILE_NAME: String = "product.yaml"
    const val LEGACY_PROPERTIES_FILE_NAME: String = "product.properties"

    data class YprYmsConfig(
        var ymsConsoleUrl: String = "",
        var ymsConsoleEnv: String = "dev",
        var ymsConsoleAccessKey: String = "",
        var ymsConsoleAccessSecret: String = "",
        var ymsConsoleTenantId: String = ""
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
        var showVersion: String = "c.V3.R6_2407",
        var productLineCode: String = "",
        var productLine: String = "",
        var domainCloud: String = "",
        var domainCloudName: String = "",
        var domain: String = "",
        var domainName: String = "",
        var address: String = "/",
        var ymsConfig: YprYmsConfig = YprYmsConfig(),
        var dependencies: MutableList<YprDependencyItem> = mutableListOf()
    )

    @JvmStatic
    fun toYaml(config: YprProductConfig): String {
        val root = LinkedHashMap<String, Any>()
        root["code"] = config.code
        root["name"] = config.name
        root["description"] = config.description
        root["showVersion"] = config.showVersion
        root["productLineCode"] = config.productLineCode
        root["productLine"] = config.productLine
        root["domainCloud"] = config.domainCloud
        root["domainCloudName"] = config.domainCloudName
        root["domain"] = config.domain
        root["domainName"] = config.domainName
        root["address"] = config.address.ifBlank { "/" }

        val ymsMap = LinkedHashMap<String, Any>()
        ymsMap["ymsConsoleUrl"] = config.ymsConfig.ymsConsoleUrl
        ymsMap["ymsConsoleEnv"] = config.ymsConfig.ymsConsoleEnv.ifBlank { "dev" }
        ymsMap["ymsConsoleAccessKey"] = config.ymsConfig.ymsConsoleAccessKey
        ymsMap["ymsConsoleAccessSecret"] = config.ymsConfig.ymsConsoleAccessSecret
        ymsMap["ymsConsoleTenantId"] = config.ymsConfig.ymsConsoleTenantId
        root["ymsConfig"] = ymsMap

        val depsList = config.dependencies.mapIndexed { idx, dep ->
            LinkedHashMap<String, Any>().apply {
                put("code", dep.code)
                put("name", dep.name.ifBlank { dep.code })
                put("type", dep.type.ifBlank { "APPLICATION" })
                put("productLine", dep.productLine)
                put("productLineName", dep.productLineName)
                put("domain", dep.domain)
                put("domainName", dep.domainName)
                put("subDomain", dep.subDomain)
                put("subDomainName", dep.subDomainName)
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
            ymsConsoleTenantId = ymsRaw.str("ymsConsoleTenantId")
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

        return YprProductConfig(
            code = map.str("code"),
            name = map.str("name"),
            description = map.str("description"),
            showVersion = map.str("showVersion").ifBlank { "c.V3.R6_2407" },
            productLineCode = map.str("productLineCode"),
            productLine = map.str("productLine"),
            domainCloud = map.str("domainCloud"),
            domainCloudName = map.str("domainCloudName"),
            domain = map.str("domain"),
            domainName = map.str("domainName"),
            address = map.str("address").ifBlank { "/" },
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

        val moduleCodes = prop("dependencies", "modules", "product.modules")
            .split(',', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val deps = moduleCodes.mapIndexed { idx, mod ->
            YprDependencyItem(
                code = mod,
                name = prop("module.$mod.name").ifBlank { mod },
                type = prop("module.$mod.type").ifBlank { "APPLICATION" },
                orderBy = idx,
                installFlag = true
            )
        }.toMutableList()

        return YprProductConfig(
            code = prop("code", "product.code"),
            name = prop("name", "product.name"),
            description = prop("description", "product.description"),
            showVersion = prop("showVersion", "product.showVersion", "version").ifBlank { "c.V3.R6_2407" },
            productLineCode = prop("productLineCode", "product.productLineCode"),
            productLine = prop("productLine", "product.productLine"),
            domainCloud = prop("domainCloud", "product.domainCloud"),
            domainCloudName = prop("domainCloudName", "product.domainCloudName"),
            domain = prop("domain", "product.domain"),
            domainName = prop("domainName", "product.domainName"),
            address = prop("address", "product.address").ifBlank { "/" },
            ymsConfig = YprYmsConfig(
                ymsConsoleUrl = prop("ymsConfig.ymsConsoleUrl", "ymsConsoleUrl"),
                ymsConsoleEnv = prop("ymsConfig.ymsConsoleEnv", "ymsConsoleEnv").ifBlank { "dev" },
                ymsConsoleAccessKey = prop("ymsConfig.ymsConsoleAccessKey", "ymsConsoleAccessKey"),
                ymsConsoleAccessSecret = prop("ymsConfig.ymsConsoleAccessSecret", "ymsConsoleAccessSecret"),
                ymsConsoleTenantId = prop("ymsConfig.ymsConsoleTenantId", "ymsConsoleTenantId")
            ),
            dependencies = deps
        )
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

        val yamlPath = discDir.resolve(PRODUCT_YAML_FILE_NAME)
        if (!yamlPath.isRegularFile()) {
            val legacyProps = discDir.resolve(LEGACY_PROPERTIES_FILE_NAME)
            val initialConfig = if (legacyProps.isRegularFile()) {
                migrateFromProperties(Files.readString(legacyProps, StandardCharsets.UTF_8))
            } else {
                defaultConfigSupplier?.invoke() ?: YprProductConfig(code = cleanName, name = cleanName)
            }
            saveDiscConfig(discDir, initialConfig)
        }
        return discDir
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
        return YprProductConfig(code = fallbackName, name = fallbackName)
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
                updated.add(YprDependencyItem(code = code, name = code, orderBy = idx, installFlag = true))
            }
            idx++
        }
        // Preserve any extra external/manual dependency entries already declared in product.yaml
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
