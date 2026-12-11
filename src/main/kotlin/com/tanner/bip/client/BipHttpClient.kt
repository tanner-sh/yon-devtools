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

    private fun currentClient(): HttpClient {
        val sslContext = resolvePlatformSslContext()
        val cached = cachedClientPair
        if (cached != null && cached.first === sslContext) {
            return cached.second
        }
        val built = HttpClient.newBuilder()
            .sslContext(sslContext)
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL)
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
        val uri = URI.create(translatedUrl)
        val token = YycTokenSigner.signUri(accessKey, accessSecret, uri)
        val reqBuilder = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(60))
            .GET()
            .header("Content-Type", "application/json")
            .header(YycTokenSigner.HEADER_YYC_TOKEN, token)
        extraHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }

        val resp = sendSafely(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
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
        val uri = URI.create(translatedUrl)
        val token = YycTokenSigner.signUri(accessKey, accessSecret, uri)
        val reqBuilder = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(60))
            .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
            .header("Content-Type", "application/json")
            .header(YycTokenSigner.HEADER_YYC_TOKEN, token)
        extraHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }

        val resp = sendSafely(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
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
        val uri = URI.create(translatedUrl)
        val token = YycTokenSigner.signUri(ak, sk, uri)
        val reqBuilder = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofMinutes(3))
            .GET()
            .header(YycTokenSigner.HEADER_YYC_TOKEN, token)
        extraHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }

        val resp = sendSafely(reqBuilder.build(), HttpResponse.BodyHandlers.ofByteArray())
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
        val cookie = resolveCookieOrThrow(project, originUrl)
        val translated = BipEndpointResolver.translateEndpointUrl(rawUrl, BipEndpointResolver.AuthMode.COOKIE)
        val reqBuilder = HttpRequest.newBuilder(URI.create(translated))
            .timeout(Duration.ofMinutes(3))
            .GET()
            .header("Cookie", cookie)
            .header("Origin", BipEndpointResolver.normalizeOrigin(originUrl))
        extraHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }
        val resp = sendSafely(reqBuilder.build(), HttpResponse.BodyHandlers.ofByteArray())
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
        val cookie = resolveCookieOrThrow(project, originUrl)
        val translated = BipEndpointResolver.translateEndpointUrl(rawUrl, BipEndpointResolver.AuthMode.COOKIE)
        val req = HttpRequest.newBuilder(URI.create(translated))
            .timeout(Duration.ofMinutes(5))
            .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
            .header("Content-Type", "application/json")
            .header("Cookie", cookie)
            .header("Origin", BipEndpointResolver.normalizeOrigin(originUrl))
            .build()
        val resp = sendSafely(req, HttpResponse.BodyHandlers.ofByteArray())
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
        val reqBuilder = HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(5)).GET()
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        val resp = sendSafely(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream())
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
        val fromCdp = cdpCookieResolver?.invoke(project, originUrl)
            ?.let(::normalizeSessionCookieHeader)
            .orEmpty()
        if (fromCdp.isNotEmpty()) {
            BipCredentialStore.setAutoSessionCookie(project, fromCdp)
            return fromCdp
        }
        val rawManual = BipCredentialStore.getManualSessionCookie(project).trim()
        val normalizedManual = normalizeSessionCookieHeader(rawManual)
        if (!normalizedManual.isNullOrEmpty()) {
            return normalizedManual
        }
        val rawAuto = BipCredentialStore.getAutoSessionCookie(project).trim()
        val normalizedAuto = normalizeSessionCookieHeader(rawAuto)
        if (!normalizedAuto.isNullOrEmpty()) {
            return normalizedAuto
        }
        if (rawAuto.isNotEmpty()) {
            BipCredentialStore.setAutoSessionCookie(project, "")
        }
        throw BusinessException(
            "该接口需要工作台登录会话 Cookie (yht_access_token)。请先通过「打开联调工作台 (Chrome)」登录一次，或在旗舰版高级设置中填入会话 Cookie。"
        )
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
