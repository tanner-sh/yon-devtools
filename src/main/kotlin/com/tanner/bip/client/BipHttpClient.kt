package com.tanner.bip.client

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.util.net.ssl.CertificateManager
import com.tanner.base.BusinessException
import com.tanner.bip.config.BipCredentialStore
import com.tanner.bip.config.BipProjectSettings
import com.tanner.bip.yms.ChromeCdpLauncher
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import javax.net.ssl.SSLContext

/**
 * Pure JDK 21 HTTP client for YonBIP Flagship platform endpoints.
 * Tolerates internal enterprise self-signed certificates and signs requests via YYCToken or Session Cookie.
 */
object BipHttpClient {

    data class BinaryResponse(
        val statusCode: Int,
        val contentType: String,
        val body: ByteArray
    ) {
        fun bodyAsUtf8(): String = String(body, StandardCharsets.UTF_8)
    }

    @Volatile
    var cdpCookieResolver: ((Project, String) -> String?)? = ChromeCdpLauncher::extractCookiesForOrigin

    private const val MAX_REDIRECT_HOPS = 5
    private val SENSITIVE_AUTH_HEADERS = setOf(
        YycTokenSigner.HEADER_YYC_TOKEN.lowercase(),
        "cookie",
        "authorization",
        "proxy-authorization"
    )

    private fun currentClient(): HttpClient {
        val sslContext = resolvePlatformSslContext()
        val cached = cachedClientPair
        if (cached != null && cached.first === sslContext) {
            return cached.second
        }
        // Redirects are handled explicitly so custom YYCToken / Cookie headers are NEVER leaked across origins
        // and same-origin redirects re-sign YYCToken for the target URI.
        val built = HttpClient.newBuilder()
            .sslContext(sslContext)
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()
        cachedClientPair = sslContext to built
        return built
    }

    @Volatile
    private var cachedClientPair: Pair<SSLContext, HttpClient>? = null

    @JvmStatic
    @Throws(BusinessException::class)
    fun getWithAkSk(
        project: Project,
        rawUrl: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): String {
        val (ak, sk) = requireAkSk(project)
        return getWithAkSk(rawUrl, ak, sk, extraHeaders)
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun getWithAkSk(
        rawUrl: String,
        accessKey: String,
        accessSecret: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): String {
        val translatedUrl = BipEndpointResolver.translateEndpointUrl(rawUrl, BipEndpointResolver.AuthMode.AK_SK)
        val initialUri = URI.create(translatedUrl)
        val resp = executeWithControlledRedirects(
            initialUri = initialUri,
            method = "GET",
            bodyBytes = null,
            timeout = Duration.ofSeconds(60),
            baseHeaders = extraHeaders + ("Content-Type" to "application/json"),
            perHopAuthHeaders = { hopUri ->
                mapOf(YycTokenSigner.HEADER_YYC_TOKEN to YycTokenSigner.signUri(accessKey, accessSecret, hopUri))
            },
            allowCrossOriginWithoutAuth = false,
            handler = HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
        )
        if (resp.statusCode() !in 200..299) {
            throw BusinessException("请求平台接口失败 (HTTP ${resp.statusCode()}): ${resp.body().take(300)}")
        }
        return resp.body()
    }

    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun postJsonWithAkSk(
        project: Project,
        rawUrl: String,
        jsonBody: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): String {
        val (ak, sk) = requireAkSk(project)
        return postJsonWithAkSk(rawUrl, jsonBody, ak, sk, extraHeaders)
    }

    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun postJsonWithAkSk(
        rawUrl: String,
        jsonBody: String,
        accessKey: String,
        accessSecret: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): String {
        val translatedUrl = BipEndpointResolver.translateEndpointUrl(rawUrl, BipEndpointResolver.AuthMode.AK_SK)
        val initialUri = URI.create(translatedUrl)
        val resp = executeWithControlledRedirects(
            initialUri = initialUri,
            method = "POST",
            bodyBytes = jsonBody.toByteArray(StandardCharsets.UTF_8),
            timeout = Duration.ofSeconds(60),
            baseHeaders = extraHeaders + ("Content-Type" to "application/json"),
            perHopAuthHeaders = { hopUri ->
                mapOf(YycTokenSigner.HEADER_YYC_TOKEN to YycTokenSigner.signUri(accessKey, accessSecret, hopUri))
            },
            allowCrossOriginWithoutAuth = false,
            handler = HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
        )
        if (resp.statusCode() !in 200..299) {
            throw BusinessException("请求平台接口失败 (HTTP ${resp.statusCode()}): ${resp.body().take(300)}")
        }
        return resp.body()
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun downloadBytesWithAkSk(
        project: Project,
        rawUrl: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): BinaryResponse {
        if (BipEndpointResolver.requiresSessionCookie(rawUrl)) {
            throw BusinessException("该工作台接口不支持 AK/SK (YYCToken) 鉴权，必须使用工作台登录会话 Cookie (yht_access_token)")
        }
        val (ak, sk) = requireAkSk(project)
        val translatedUrl = BipEndpointResolver.translateEndpointUrl(rawUrl, BipEndpointResolver.AuthMode.AK_SK)
        val initialUri = URI.create(translatedUrl)
        val resp = executeWithControlledRedirects(
            initialUri = initialUri,
            method = "GET",
            bodyBytes = null,
            timeout = Duration.ofMinutes(3),
            baseHeaders = extraHeaders,
            perHopAuthHeaders = { hopUri ->
                mapOf(YycTokenSigner.HEADER_YYC_TOKEN to YycTokenSigner.signUri(ak, sk, hopUri))
            },
            allowCrossOriginWithoutAuth = false,
            handler = HttpResponse.BodyHandlers.ofByteArray()
        )
        val contentType = resp.headers().firstValue("content-type").orElse("")
        return BinaryResponse(resp.statusCode(), contentType, resp.body())
    }

    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun getBytesWithCookie(
        project: Project,
        rawUrl: String,
        originUrl: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): BinaryResponse {
        val translated = BipEndpointResolver.translateEndpointUrl(rawUrl, BipEndpointResolver.AuthMode.COOKIE)
        val targetUri = URI.create(translated)
        requireCookieTargetMatchesOrigin(targetUri, originUrl)
        val cookie = resolveCookieOrThrow(project, originUrl)
        val normalizedOrigin = BipEndpointResolver.normalizeOrigin(originUrl)
        val resp = executeWithControlledRedirects(
            initialUri = targetUri,
            method = "GET",
            bodyBytes = null,
            timeout = Duration.ofMinutes(3),
            baseHeaders = extraHeaders + ("Origin" to normalizedOrigin),
            perHopAuthHeaders = { mapOf("Cookie" to cookie) },
            allowCrossOriginWithoutAuth = false,
            handler = HttpResponse.BodyHandlers.ofByteArray()
        )
        val contentType = resp.headers().firstValue("content-type").orElse("")
        return BinaryResponse(resp.statusCode(), contentType, resp.body())
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun postJsonBytesWithCookie(
        project: Project,
        rawUrl: String,
        jsonBody: String,
        originUrl: String
    ): BinaryResponse {
        val translated = BipEndpointResolver.translateEndpointUrl(rawUrl, BipEndpointResolver.AuthMode.COOKIE)
        val targetUri = URI.create(translated)
        requireCookieTargetMatchesOrigin(targetUri, originUrl)
        val cookie = resolveCookieOrThrow(project, originUrl)
        val normalizedOrigin = BipEndpointResolver.normalizeOrigin(originUrl)
        val resp = executeWithControlledRedirects(
            initialUri = targetUri,
            method = "POST",
            bodyBytes = jsonBody.toByteArray(StandardCharsets.UTF_8),
            timeout = Duration.ofMinutes(5),
            baseHeaders = mapOf(
                "Content-Type" to "application/json",
                "Origin" to normalizedOrigin
            ),
            perHopAuthHeaders = { mapOf("Cookie" to cookie) },
            allowCrossOriginWithoutAuth = false,
            handler = HttpResponse.BodyHandlers.ofByteArray()
        )
        val contentType = resp.headers().firstValue("content-type").orElse("")
        return BinaryResponse(resp.statusCode(), contentType, resp.body())
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun downloadStreamToFile(
        uri: URI,
        headers: Map<String, String>,
        targetFile: Path
    ) {
        val authHeaders = headers.filterKeys { it.lowercase() in SENSITIVE_AUTH_HEADERS }
        val nonAuthHeaders = headers.filterKeys { it.lowercase() !in SENSITIVE_AUTH_HEADERS }
        val resp = executeWithControlledRedirects(
            initialUri = uri,
            method = "GET",
            bodyBytes = null,
            timeout = Duration.ofMinutes(5),
            baseHeaders = nonAuthHeaders,
            perHopAuthHeaders = { authHeaders },
            allowCrossOriginWithoutAuth = true,
            handler = HttpResponse.BodyHandlers.ofInputStream()
        )
        if (resp.statusCode() !in 200..299) {
            throw BusinessException("下载文件失败 (HTTP ${resp.statusCode()}): $uri")
        }
        Files.createDirectories(targetFile.parent)
        resp.body().use { input: InputStream ->
            Files.copy(input, targetFile, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun resolveCookieOrThrow(project: Project, originUrl: String): String {
        val normalizedOrigin = BipEndpointResolver.normalizeOrigin(originUrl)
        val fromCdp = cdpCookieResolver?.invoke(project, normalizedOrigin)
            ?.let(::normalizeSessionCookieHeader)
            .orEmpty()
        if (fromCdp.isNotEmpty()) {
            BipCredentialStore.setAutoSessionCookie(project, fromCdp, normalizedOrigin)
            return fromCdp
        }
        val rawManual = BipCredentialStore.getManualSessionCookie(project, normalizedOrigin).trim()
        val normalizedManual = normalizeSessionCookieHeader(rawManual)
        if (!normalizedManual.isNullOrEmpty()) {
            return normalizedManual
        }
        val rawAuto = BipCredentialStore.getAutoSessionCookie(project, normalizedOrigin).trim()
        val normalizedAuto = normalizeSessionCookieHeader(rawAuto)
        if (!normalizedAuto.isNullOrEmpty()) {
            return normalizedAuto
        }
        if (rawAuto.isNotEmpty()) {
            BipCredentialStore.setAutoSessionCookie(project, "", normalizedOrigin)
        }
        throw BusinessException(
            "该接口需要当前工作台 ($normalizedOrigin) 的登录会话 Cookie (yht_access_token)。请先通过「打开联调工作台 (Chrome)」登录当前平台，或在旗舰版高级设置中更新当前平台的会话 Cookie。"
        )
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun requireCookieTargetMatchesOrigin(targetUri: URI, originUrl: String) {
        val expectedOrigin = BipEndpointResolver.normalizeOrigin(originUrl).lowercase()
        val actualOrigin = BipEndpointResolver.normalizeOrigin(targetUri.toString()).lowercase()
        if (expectedOrigin.isEmpty() || actualOrigin.isEmpty() || expectedOrigin != actualOrigin) {
            throw BusinessException("拒绝跨源发送工作台会话 Cookie：请求目标 ($actualOrigin) 与登录来源 ($expectedOrigin) 不一致")
        }
    }

    @JvmStatic
    fun isSameOriginAndNoSchemeDowngrade(sourceUri: URI, targetUri: URI): Boolean {
        val srcScheme = sourceUri.scheme?.lowercase().orEmpty()
        val dstScheme = targetUri.scheme?.lowercase().orEmpty()
        if (srcScheme == "https" && dstScheme == "http") {
            return false
        }
        val srcOrigin = BipEndpointResolver.normalizeOrigin(sourceUri.toString()).lowercase()
        val dstOrigin = BipEndpointResolver.normalizeOrigin(targetUri.toString()).lowercase()
        return srcOrigin.isNotEmpty() && srcOrigin == dstOrigin
    }

    internal fun <T> executeWithControlledRedirects(
        initialUri: URI,
        method: String,
        bodyBytes: ByteArray?,
        timeout: Duration,
        baseHeaders: Map<String, String>,
        perHopAuthHeaders: (URI) -> Map<String, String>,
        allowCrossOriginWithoutAuth: Boolean,
        handler: HttpResponse.BodyHandler<T>
    ): HttpResponse<T> {
        var currentUri = initialUri
        var currentMethod = method.uppercase()
        var currentBody = bodyBytes
        var crossedOrigin = false

        for (hop in 0..MAX_REDIRECT_HOPS) {
            val builder = HttpRequest.newBuilder(currentUri).timeout(timeout)
            when (currentMethod) {
                "GET" -> builder.GET()
                "HEAD" -> builder.method("HEAD", HttpRequest.BodyPublishers.noBody())
                else -> {
                    val publisher = if (currentBody != null) {
                        HttpRequest.BodyPublishers.ofByteArray(currentBody)
                    } else {
                        HttpRequest.BodyPublishers.noBody()
                    }
                    builder.method(currentMethod, publisher)
                }
            }
            for ((k, v) in baseHeaders) {
                if (crossedOrigin && k.lowercase() in SENSITIVE_AUTH_HEADERS) continue
                if (currentMethod == "GET" && k.equals("Content-Type", ignoreCase = true) && currentBody == null) {
                    if (hop > 0) continue
                }
                builder.header(k, v)
            }
            if (!crossedOrigin) {
                for ((k, v) in perHopAuthHeaders(currentUri)) {
                    if (v.isNotEmpty()) {
                        builder.header(k, v)
                    }
                }
            }

            val resp = sendSafely(builder.build(), handler)
            val code = resp.statusCode()
            if (code !in setOf(301, 302, 303, 307, 308)) {
                return resp
            }
            val location = resp.headers().firstValue("location").orElse("").trim()
            if (location.isEmpty()) {
                return resp
            }
            if (hop == MAX_REDIRECT_HOPS) {
                throw BusinessException("请求重定向次数过多 (> $MAX_REDIRECT_HOPS): $initialUri")
            }

            // Close any InputStream body on intermediate redirect hop so sockets don't leak
            val bodyObj = resp.body()
            if (bodyObj is InputStream) {
                runCatching { bodyObj.close() }
            }

            val nextUri = try {
                currentUri.resolve(location)
            } catch (e: Exception) {
                throw BusinessException("非法的重定向目标地址 ($location): ${e.message}")
            }

            val sameOrigin = isSameOriginAndNoSchemeDowngrade(currentUri, nextUri)
            if (!sameOrigin) {
                val hasAuth = perHopAuthHeaders(currentUri).any { it.value.isNotBlank() } ||
                    baseHeaders.any { it.key.lowercase() in SENSITIVE_AUTH_HEADERS && it.value.isNotBlank() }
                if (hasAuth && !allowCrossOriginWithoutAuth) {
                    throw BusinessException(
                        "平台接口返回跨源或协议降级重定向 ($currentUri -> $nextUri)，已阻止携带鉴权凭证转发"
                    )
                }
                if (currentUri.scheme.equals("https", ignoreCase = true) &&
                    nextUri.scheme.equals("http", ignoreCase = true)
                ) {
                    throw BusinessException("拒绝从 HTTPS 降级重定向至明文 HTTP ($currentUri -> $nextUri)")
                }
                crossedOrigin = true
            }

            if (code == 303 || ((code == 301 || code == 302) && currentMethod == "POST")) {
                currentMethod = "GET"
                currentBody = null
            }
            currentUri = nextUri
        }
        throw BusinessException("请求重定向超出上限: $initialUri")
    }

    /**
     * Validates that a Cookie header string carries a non-empty `yht_access_token` (aligned with official YonCode),
     * or wraps a bare token string pasted manually by the user into `yht_access_token=<token>`.
     * Rejects unauthenticated pre-login cookie snapshots (e.g. `rdbga` / `JSESSIONID` only).
     */
    @JvmStatic
    fun normalizeSessionCookieHeader(rawCookie: String?): String? {
        val trimmed = rawCookie?.trim()?.trimEnd(';')?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (!trimmed.contains('=')) {
            return "${ChromeCdpLauncher.SESSION_TOKEN_COOKIE_NAME}=$trimmed"
        }
        val hasAccessToken = trimmed.split(';')
            .any { segment ->
                val eq = segment.indexOf('=')
                if (eq <= 0) {
                    false
                } else {
                    val name = segment.substring(0, eq).trim()
                    val value = segment.substring(eq + 1).trim()
                    name.equals(ChromeCdpLauncher.SESSION_TOKEN_COOKIE_NAME, ignoreCase = true) && value.isNotEmpty()
                }
            }
        return if (hasAccessToken) trimmed else null
    }

    private fun requireAkSk(project: Project): Pair<String, String> {
        val settings = BipProjectSettings.getInstance(project)
        settings.hydrateFromVsCodeIfMissing(project)
        val ak = settings.state.accessKey.trim()
        val sk = BipCredentialStore.getAccessSecret(project).trim()
        if (ak.isEmpty() || sk.isEmpty()) {
            throw BusinessException("请先在「Tools -> Yon DevTools -> YonBIP 旗舰版」中配置 AccessKey 与 AccessSecret")
        }
        return ak to sk
    }

    private fun <T> sendSafely(request: HttpRequest, handler: HttpResponse.BodyHandler<T>): HttpResponse<T> {
        return try {
            currentClient().send(request, handler)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw BusinessException("网络请求已中断: ${e.message}")
        } catch (e: Exception) {
            throw BusinessException("连接平台失败 (${request.uri().host}): ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * Uses IntelliJ's native [CertificateManager] trust chain (which validates standard CAs and prompts
     * the user with IDEA's native untrusted-certificate dialog for internal self-signed private clouds),
     * falling back to the JVM default [SSLContext] in headless unit tests.
     */
    @JvmStatic
    fun resolvePlatformSslContext(): SSLContext {
        val app = ApplicationManager.getApplication()
        if (app != null && !app.isDisposed) {
            runCatching { CertificateManager.getInstance().sslContext }.getOrNull()?.let { return it }
        }
        return SSLContext.getDefault()
    }
}
