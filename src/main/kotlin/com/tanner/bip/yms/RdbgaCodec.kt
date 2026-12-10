package com.tanner.bip.yms

import com.intellij.openapi.project.Project
import com.tanner.bip.client.BipNetworkUtil
import com.tanner.bip.config.BipProjectSettings
import java.nio.charset.StandardCharsets
import java.nio.file.Paths
import java.util.Base64

object RdbgaCodec {

    const val COOKIE_NAME: String = "rdbga"

    data class RdbgaItem(
        val module: String,
        val context: String,
        val host: String,
        val port: Int
    ) {
        fun normalizedContext(): String {
            val trimmed = context.trim()
            if (trimmed.isEmpty()) {
                return "/${module.trim()}"
            }
            return if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        }

        fun formatEntry(): String = "${module.trim()},${normalizedContext()}@${host.trim()}:$port"
    }

    data class ResolvedProjectRdbga(
        val plain: String,
        val base64: String,
        val bindIp: String,
        val port: Int,
        val items: List<RdbgaItem>
    )

    @JvmStatic
    fun mergeAndFormatPlain(
        localItems: List<RdbgaItem>,
        externalRawEntries: String? = null
    ): String {
        val ordered = LinkedHashMap<String, RdbgaItem>()
        for (item in localItems) {
            if (item.module.isNotBlank() && item.host.isNotBlank() && item.port > 0) {
                ordered[item.module.trim()] = item
            }
        }
        for (ext in parsePlain(externalRawEntries)) {
            ordered[ext.module.trim()] = ext
        }
        return ordered.values.joinToString(";") { it.formatEntry() }
    }

    @JvmStatic
    fun encodeBase64(plainRdbga: String): String {
        if (plainRdbga.isBlank()) return ""
        return Base64.getEncoder().encodeToString(plainRdbga.toByteArray(StandardCharsets.UTF_8))
    }

    @JvmStatic
    fun mergeAndEncodeBase64(
        localItems: List<RdbgaItem>,
        externalRawEntries: String? = null
    ): String = encodeBase64(mergeAndFormatPlain(localItems, externalRawEntries))

    @JvmStatic
    fun parsePlain(raw: String?): List<RdbgaItem> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return emptyList()
        val result = mutableListOf<RdbgaItem>()
        for (segment in text.split(";")) {
            val entry = segment.trim()
            if (entry.isEmpty()) continue
            val commaIdx = entry.indexOf(',')
            val atIdx = entry.lastIndexOf('@')
            val colonIdx = entry.lastIndexOf(':')
            if (commaIdx <= 0 || atIdx <= commaIdx + 1 || colonIdx <= atIdx + 1) continue
            val module = entry.substring(0, commaIdx).trim()
            val context = entry.substring(commaIdx + 1, atIdx).trim()
            val host = entry.substring(atIdx + 1, colonIdx).trim()
            val port = entry.substring(colonIdx + 1).trim().toIntOrNull() ?: continue
            if (module.isNotEmpty() && host.isNotEmpty() && port in 1..65535) {
                result.add(RdbgaItem(module, context, host, port))
            }
        }
        return result
    }

    @JvmStatic
    fun resolveForProject(project: Project): ResolvedProjectRdbga {
        val bipSettings = BipProjectSettings.getInstance(project)
        val state = bipSettings.state
        val bindIp = BipNetworkUtil.resolveLocalBindIpv4(state.serverBindAddress, state.serverBindAddressPattern)
        val port = state.serverPort
        val ymsHome = bipSettings.effectiveYmsHome(project)

        val contextByModule = LinkedHashMap<String, String>()
        for (dep in YmsHomeDeployService.scanDeployedModules(ymsHome)) {
            contextByModule[dep.name] = dep.context
        }
        val basePath = project.basePath
        if (!basePath.isNullOrBlank()) {
            for (ms in YmsWorkspaceScanner.scan(Paths.get(basePath)).microservices) {
                contextByModule.putIfAbsent(ms.moduleName, ms.contextPath)
            }
        }

        val targetNames = if (state.selectedModules.isNotEmpty()) {
            state.selectedModules.filter { it.isNotBlank() }
        } else {
            contextByModule.keys.toList()
        }

        val localItems = targetNames.distinct().map { modName ->
            val ctx = contextByModule[modName] ?: "/$modName"
            RdbgaItem(modName, ctx, bindIp, port)
        }
        val plain = mergeAndFormatPlain(localItems, state.externalRdbgaEntries)
        val encoded = encodeBase64(plain)
        return ResolvedProjectRdbga(
            plain = plain,
            base64 = encoded,
            bindIp = bindIp,
            port = port,
            items = parsePlain(plain)
        )
    }
}
