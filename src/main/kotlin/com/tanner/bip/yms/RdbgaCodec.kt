package com.tanner.bip.yms

import java.nio.charset.StandardCharsets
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
}
