package com.tanner.bip.client

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Calendar
import java.util.TimeZone
import java.util.TreeMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure Kotlin implementation of Yonyou Flagship AK/SK -> YYCToken signing protocol
 * (aligned bit-for-bit with com.yonyou.iuap.yms.http.util.SignUtils).
 */
object YycTokenSigner {

    const val HEADER_YYC_TOKEN: String = "YYCToken"
    private const val EXCLUDED_PARAM_KEY: String = "YYCtoken"
    private const val PARAM_MAX_LENGTH: Int = 1024

    private val COMPACT_GSON = GsonBuilder().disableHtmlEscaping().create()

    @JvmStatic
    @JvmOverloads
    fun signUri(
        accessKey: String,
        accessSecret: String,
        uri: URI,
        formParams: Map<String, List<String?>> = emptyMap(),
        nowMillis: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        require(accessKey.isNotBlank()) { "accessKey 不能为空" }
        require(accessSecret.isNotBlank()) { "accessSecret 不能为空" }

        val accessTs = computeAccessTs(nowMillis, timeZone)
        val domain = extractDomain(uri)
        val signKey = buildSignKey(accessKey, accessSecret, accessTs, domain)
        val params = collectSortedParams(uri, formParams)
        return buildSignedJwt(accessKey, domain, accessTs, signKey, params)
    }

    @JvmStatic
    fun computeAccessTs(
        nowMillis: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        val calendar = Calendar.getInstance(timeZone)
        calendar.timeInMillis = nowMillis
        val flooredMinute = (calendar.get(Calendar.MINUTE) / 10) * 10
        calendar.set(Calendar.MINUTE, flooredMinute)
        calendar.set(Calendar.SECOND, 0)
        calendar.set(Calendar.MILLISECOND, 0)
        return calendar.timeInMillis.toString()
    }

    @JvmStatic
    fun extractDomain(uri: URI): String {
        val raw = uri.toString()
        val queryIdx = raw.indexOf('?')
        return if (queryIdx >= 0) raw.substring(0, queryIdx) else raw
    }

    @JvmStatic
    fun buildSignKey(
        accessKey: String,
        accessSecret: String,
        accessTs: String,
        domain: String
    ): String {
        var strippedDomain = domain
        while (strippedDomain.endsWith("/")) {
            strippedDomain = strippedDomain.substring(0, strippedDomain.length - 1)
        }
        val source = accessKey + accessSecret + accessTs + strippedDomain
        val sha256 = MessageDigest.getInstance("SHA-256")
            .digest(source.toByteArray(StandardCharsets.UTF_8))
        return Base64.getEncoder().encodeToString(sha256)
    }

    @JvmStatic
    fun collectSortedParams(
        uri: URI,
        formParams: Map<String, List<String?>> = emptyMap()
    ): TreeMap<String, MutableList<String?>> {
        val result = TreeMap<String, MutableList<String?>>()
        for ((k, values) in formParams) {
            result.getOrPut(k) { mutableListOf() }.addAll(values)
        }
        val query = uri.query
        if (!query.isNullOrBlank()) {
            for (pair in query.split("&")) {
                if (pair.isBlank()) continue
                val parts = pair.split("=")
                val key = parts[0]
                val value = if (parts.size > 1) parts[1] else null
                result.getOrPut(key) { mutableListOf() }.add(value)
            }
        }
        result.remove(EXCLUDED_PARAM_KEY)
        return result
    }

    internal fun buildSignedJwt(
        accessKey: String,
        domain: String,
        accessTs: String,
        signKey: String,
        params: TreeMap<String, MutableList<String?>>
    ): String {
        val headerObj = JsonObject().apply {
            addProperty("alg", "HS256")
            addProperty("typ", "JWT")
        }

        val epochSeconds = accessTs.toLong() / 1000L
        val payloadObj = JsonObject().apply {
            addProperty("iss", accessKey)
            addProperty("sub", domain)
            addProperty("iat", epochSeconds)
            addProperty("exp", epochSeconds)
            for ((key, values) in params) {
                if (values.isEmpty()) continue
                val normalized = values.map { it ?: "" }
                if (normalized.size == 1) {
                    addProperty(key, truncateLargeParam(normalized[0]))
                } else {
                    val arr = JsonArray()
                    normalized.forEach { arr.add(it) }
                    add(key, arr)
                }
            }
        }

        val encoder = Base64.getUrlEncoder().withoutPadding()
        val headerSegment = encoder.encodeToString(COMPACT_GSON.toJson(headerObj).toByteArray(StandardCharsets.UTF_8))
        val payloadSegment = encoder.encodeToString(COMPACT_GSON.toJson(payloadObj).toByteArray(StandardCharsets.UTF_8))
        val signingInput = "$headerSegment.$payloadSegment"

        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(signKey.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        val signatureBytes = mac.doFinal(signingInput.toByteArray(StandardCharsets.UTF_8))
        val signatureSegment = encoder.encodeToString(signatureBytes)
        return "$signingInput.$signatureSegment"
    }

    internal fun truncateLargeParam(value: String): String {
        return if (value.length >= PARAM_MAX_LENGTH) value.hashCode().toString() else value
    }
}
