package com.tanner.bip.client

import com.intellij.openapi.project.Project
import com.tanner.base.BusinessException
import com.tanner.bip.config.BipCredentialStore
import com.tanner.bip.config.BipProjectSettings
import com.tanner.bip.yms.ChromeCdpLauncher
import java.io.InputStream
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.time.Duration
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedTrustManager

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

    private val client: HttpClient by lazy {
        HttpClient.newBuilder()
            .sslContext(createPermissiveSslContext())
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()
    }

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
    @Throws(BusinessException::class)
    fun downloadBytesWithAkSk(
        project: Project,
        rawUrl: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): BinaryResponse {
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
    @Throws(BusinessException::class)
    fun getBytesWithCookie(
        project: Project,
        rawUrl: String,
        originUrl: String
    ): BinaryResponse {
        val cookie = resolveCookieOrThrow(project, originUrl)
        val translated = BipEndpointResolver.translateEndpointUrl(rawUrl, BipEndpointResolver.AuthMode.COOKIE)
        val req = HttpRequest.newBuilder(URI.create(translated))
            .timeout(Duration.ofMinutes(3))
            .GET()
            .header("Cookie", cookie)
            .header("Origin", BipEndpointResolver.normalizeOrigin(originUrl))
            .build()
        val resp = sendSafely(req, HttpResponse.BodyHandlers.ofByteArray())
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
        val fromCdp = cdpCookieResolver?.invoke(project, originUrl)?.trim().orEmpty()
        if (fromCdp.isNotEmpty()) {
            BipCredentialStore.setSessionCookie(project, fromCdp)
            return fromCdp
        }
        val stored = BipCredentialStore.getSessionCookie(project).trim()
        if (stored.isNotEmpty()) {
            return stored
        }
        throw BusinessException(
            "该接口需要工作台登录会话 Cookie (yht_access_token)。请先通过「打开联调工作台 (Chrome)」登录一次，或在旗舰版高级设置中填入会话 Cookie。"
        )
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
            client.send(request, handler)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw BusinessException("网络请求已中断: ${e.message}")
        } catch (e: Exception) {
            throw BusinessException("连接平台失败 (${request.uri().host}): ${e.message ?: e.javaClass.simpleName}")
        }
    }

    internal fun createPermissiveSslContext(): SSLContext {
        val trustAll = object : X509ExtendedTrustManager() {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = Unit
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit
        }
        return SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustAll), SecureRandom())
        }
    }
}
