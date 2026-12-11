package com.tanner.bip.client

import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

object BipEndpointResolver {

    enum class AuthMode {
        AK_SK,
        COOKIE
    }

    private val VERSIONED_PATHS: Map<String, Pair<String, String>> = mapOf(
        "/iuap-yms-manage/confcenter/api/v2/config/new/file" to (
            "/iuap-yms-manage/confcenter/api/v2/config/new/file" to
                "/iuap-yms-manage/confcenter/web/v2/config/new/file"
            ),
        "/iuap-yms-manage/confcenter/web/v2/config/new/file" to (
            "/iuap-yms-manage/confcenter/api/v2/config/new/file" to
                "/iuap-yms-manage/confcenter/web/v2/config/new/file"
            ),
        "/confcenter/api/v2/config/new/file" to (
            "/confcenter/api/v2/config/new/file" to
                "/iuap-yms-manage/confcenter/web/v2/config/new/file"
            ),
        "/api/v2/config/new/file" to (
            "/iuap-yms-manage/confcenter/api/v2/config/new/file" to
                "/iuap-yms-manage/confcenter/web/v2/config/new/file"
            ),
        "/iuap-yms-manage/yks-service/v1/res-pool-manager/conf/getConfigData" to (
            "/iuap-yms-manage/yks-service/v1/res-pool-manager/conf/getConfigData" to
                "/iuap-yms-manage/yks-service/v3/res-pool-manager/conf/getConfigData"
            ),
        "/iuap-yms-manage/yks-service/v3/res-pool-manager/conf/getConfigData" to (
            "/iuap-yms-manage/yks-service/v1/res-pool-manager/conf/getConfigData" to
                "/iuap-yms-manage/yks-service/v3/res-pool-manager/conf/getConfigData"
            ),
        "/iuap-yms-manage/yks-service/v1/res-pool-manager/resource_pool/downloadlog" to (
            "/iuap-yms-manage/yks-service/v1/res-pool-manager/resource_pool/downloadlog" to
                "/iuap-yms-manage/yks-service/v3/res-pool-manager/resource_pool/downloadlog"
            ),
        "/iuap-yms-manage/yks-service/v3/res-pool-manager/resource_pool/downloadlog" to (
            "/iuap-yms-manage/yks-service/v1/res-pool-manager/resource_pool/downloadlog" to
                "/iuap-yms-manage/yks-service/v3/res-pool-manager/resource_pool/downloadlog"
            ),
        "/iuap-yms-manage/confcenter/api/v2/config/generate/ymsjson" to (
            "/iuap-yms-manage/confcenter/api/v2/config/generate/ymsjson" to
                "/iuap-yms-manage/confcenter/web/v2/config/generate/ymsjson"
            ),
        "/iuap-yms-manage/confcenter/web/v2/config/generate/ymsjson" to (
            "/iuap-yms-manage/confcenter/api/v2/config/generate/ymsjson" to
                "/iuap-yms-manage/confcenter/web/v2/config/generate/ymsjson"
            ),
        "/confcenter/api/v2/config/generate/ymsjson" to (
            "/confcenter/api/v2/config/generate/ymsjson" to
                "/iuap-yms-manage/confcenter/web/v2/config/generate/ymsjson"
            )
    )

    /**
     * Workbench endpoints marked `useToken: true` in official YonCode (`yonbuilder-development-studio-explorer`),
     * which require an authenticated user/tenant session cookie (`yht_access_token`) even when AK/SK is configured.
     */
    private val COOKIE_ONLY_PATHS: Set<String> = setOf(
        "/iuap-apcom-migration/project/git_upload/yds/download",
        "/iuap-yonbuilder-designer/ybpro/engine/projectToZip",
        "/iuap-yonbuilder-designer/ybpro/engine/add"
    )

    @JvmStatic
    fun requiresSessionCookie(rawUrl: String): Boolean {
        val path = runCatching { URI.create(rawUrl.trim()).path }.getOrNull().orEmpty()
        if (path.isNotEmpty()) {
            return COOKIE_ONLY_PATHS.any { path.endsWith(it) }
        }
        return COOKIE_ONLY_PATHS.any { rawUrl.contains(it) }
    }

    @JvmStatic
    fun normalizeOrigin(rawUrl: String?): String {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return ""
        }
        val withScheme = if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }
        return try {
            val uri = URI.create(withScheme)
            val scheme = uri.scheme?.lowercase() ?: "https"
            val host = uri.host ?: return trimmed.trimEnd('/')
            val portPart = if (uri.port > 0 && !isDefaultPort(scheme, uri.port)) ":${uri.port}" else ""
            "$scheme://$host$portPart"
        } catch (_: Exception) {
            withScheme.trimEnd('/')
        }
    }

    @JvmStatic
    fun resolveYmsCloudOrigin(workbenchUrl: String?, ymsCloudUrl: String?): String {
        val cloud = normalizeOrigin(ymsCloudUrl)
        return cloud.ifBlank { normalizeOrigin(workbenchUrl) }
    }

    @JvmStatic
    fun resolveYprOrigin(workbenchUrl: String?, ymsCloudUrl: String?, yprUrl: String?): String {
        val ypr = normalizeOrigin(yprUrl)
        return ypr.ifBlank { resolveYmsCloudOrigin(workbenchUrl, ymsCloudUrl) }
    }

    @JvmStatic
    fun translateEndpointUrl(rawUrl: String, mode: AuthMode): String {
        for ((marker, pair) in VERSIONED_PATHS) {
            if (rawUrl.contains(marker)) {
                val target = if (mode == AuthMode.AK_SK) pair.first else pair.second
                return rawUrl.replace(marker, target)
            }
        }
        return rawUrl
    }

    @JvmStatic
    fun buildYmsConfigPullUrl(ymsCloudOrigin: String, envCode: String, moduleNames: List<String>): String {
        return buildYmsConfigPullCandidateUrls(ymsCloudOrigin, envCode, moduleNames).first()
    }

    /**
     * Returns ordered candidate URLs for pulling YMS config center JSON files:
     * 1. Gateway route (`/iuap-yms-manage/confcenter/api/v2/config/new/file`) which preserves `Host` header
     *    for `YYCToken` signature verification across both private-cloud OpenResty and public YMSCloud.
     * 2. Direct route (`/confcenter/api/v2/config/new/file`) for dedicated confcenter deployments.
     */
    @JvmStatic
    fun buildYmsConfigPullCandidateUrls(
        ymsCloudOrigin: String,
        envCode: String,
        moduleNames: List<String>
    ): List<String> {
        val rawTrimmed = ymsCloudOrigin.trim().trimEnd('/')
        val base = normalizeOrigin(ymsCloudOrigin)
        val env = URLEncoder.encode(envCode.ifBlank { "dev" }, StandardCharsets.UTF_8)
        val apps = URLEncoder.encode(moduleNames.joinToString(","), StandardCharsets.UTF_8)
        val query = "env=$env&version=2.0.0&c_isolate=default&apps=$apps"

        if (rawTrimmed.endsWith("/iuap-yms-manage/confcenter", ignoreCase = true) ||
            rawTrimmed.endsWith("/confcenter", ignoreCase = true)
        ) {
            val schemeAdjusted = if (rawTrimmed.startsWith("http://", true) || rawTrimmed.startsWith("https://", true)) {
                rawTrimmed
            } else {
                "https://$rawTrimmed"
            }
            return listOf(
                "$base/iuap-yms-manage/confcenter/api/v2/config/new/file?$query",
                "$schemeAdjusted/api/v2/config/new/file?$query"
            ).distinct()
        }
        return listOf(
            "$base/iuap-yms-manage/confcenter/api/v2/config/new/file?$query",
            "$base/confcenter/api/v2/config/new/file?$query"
        )
    }

    /**
     * Returns ordered candidate URLs for generating YPR disc microservice config trees (`[{"treeVo": ...}]`):
     * 1. Gateway route (`/iuap-yms-manage/confcenter/api/v2/config/generate/ymsjson`) which preserves `Host` header
     *    for `YYCToken` signature verification even when `ymsConsoleUrl` was configured as `http://<ip>/confcenter/`.
     * 2. Direct confcenter route (`/confcenter/api/v2/config/generate/ymsjson` or explicit custom subpath).
     */
    @JvmStatic
    fun buildYprGenerateYmsJsonCandidateUrls(ymsCloudOrigin: String): List<String> {
        val rawTrimmed = ymsCloudOrigin.trim().trimEnd('/')
        if (rawTrimmed.isEmpty()) return emptyList()
        val base = normalizeOrigin(ymsCloudOrigin)
        if (rawTrimmed.endsWith("/config/generate/ymsjson", ignoreCase = true)) {
            val schemeAdjusted = if (rawTrimmed.startsWith("http://", true) || rawTrimmed.startsWith("https://", true)) {
                rawTrimmed
            } else {
                "https://$rawTrimmed"
            }
            return listOf(
                "$base/iuap-yms-manage/confcenter/api/v2/config/generate/ymsjson",
                schemeAdjusted
            ).distinct()
        }
        if (rawTrimmed.endsWith("/iuap-yms-manage/confcenter", ignoreCase = true) ||
            rawTrimmed.endsWith("/confcenter", ignoreCase = true)
        ) {
            val schemeAdjusted = if (rawTrimmed.startsWith("http://", true) || rawTrimmed.startsWith("https://", true)) {
                rawTrimmed
            } else {
                "https://$rawTrimmed"
            }
            return listOf(
                "$base/iuap-yms-manage/confcenter/api/v2/config/generate/ymsjson",
                "$schemeAdjusted/api/v2/config/generate/ymsjson"
            ).distinct()
        }
        return listOf(
            "$base/iuap-yms-manage/confcenter/api/v2/config/generate/ymsjson",
            "$base/confcenter/api/v2/config/generate/ymsjson"
        )
    }

    @JvmStatic
    fun buildIpNodeMappingUrl(ymsCloudOrigin: String, envCode: String): String {
        val base = normalizeOrigin(ymsCloudOrigin)
        val env = URLEncoder.encode(envCode.ifBlank { "dev" }, StandardCharsets.UTF_8)
        return "$base/iuap-yms-manage/app-manage/v3/baremetal/queryNodeMappingByApp?envCode=$env"
    }

    @JvmStatic
    fun buildEngineScriptDownloadUrl(workbenchOrigin: String, projectCode: String): String {
        val base = normalizeOrigin(workbenchOrigin)
        val encoded = URLEncoder.encode(projectCode.trim(), StandardCharsets.UTF_8)
        return "$base/iuap-apcom-migration/project/git_upload/yds/download?projectCode=$encoded"
    }

    private fun isDefaultPort(scheme: String, port: Int): Boolean =
        (scheme == "http" && port == 80) || (scheme == "https" && port == 443)
}
