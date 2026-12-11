package com.tanner.bip.yms

import com.intellij.openapi.project.Project
import com.tanner.base.BusinessException
import com.tanner.base.YonDevToolsPaths
import com.tanner.bip.client.BipHttpClient
import com.tanner.bip.deps.BipMavenRunner
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.security.cert.X509Certificate
import javax.net.ssl.SSLSocket
import kotlin.io.path.isRegularFile

object YmsTrustStoreUtil {

    private const val DEFAULT_TRUSTSTORE_PASSWORD = "changeit"

    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun ensureYmsHomeCacerts(
        project: Project,
        ymsHome: Path,
        httpsOrigins: List<String>,
        forceRefresh: Boolean = false
    ): Path = ensureYmsHomeCacertsWithStatus(project, ymsHome, httpsOrigins, forceRefresh).first

    /**
     * Returns `(cacertsPath, updatedOnDisk)`.
     * When [forceRefresh] is `true` (e.g. manual user sync), rebuilds `cacerts` from the project JDK truststore and
     * live server certificates—preserving an existing `cacerts` intact if all configured HTTPS endpoints are unreachable.
     */
    @JvmStatic
    @Throws(BusinessException::class)
    fun ensureYmsHomeCacertsWithStatus(
        project: Project,
        ymsHome: Path,
        httpsOrigins: List<String>,
        forceRefresh: Boolean = false
    ): Pair<Path, Boolean> {
        Files.createDirectories(ymsHome)
        val targetCacerts = ymsHome.resolve("cacerts")
        val targetExisted = targetCacerts.isRegularFile()
        if (targetExisted && !forceRefresh) {
            return targetCacerts to false
        }

        val jdkHome = BipMavenRunner.resolveProjectJavaHome(project)
            ?: throw BusinessException("无法定位当前项目 JDK 主目录以生成 cacerts 信任库")

        val sourceCacerts = listOf(
            jdkHome.resolve("lib/security/cacerts"),
            jdkHome.resolve("jre/lib/security/cacerts")
        ).firstOrNull { it.isRegularFile() }
            ?: throw BusinessException("在 JDK 目录 ($jdkHome) 下未找到标准 lib/security/cacerts 文件")

        val distinctHttpsOrigins = httpsOrigins
            .map { it.trim() }
            .filter { it.startsWith("https://", ignoreCase = true) }
            .distinct()

        val tempFile = YonDevToolsPaths.createTempCacertsFile()
        try {
            Files.copy(sourceCacerts, tempFile, StandardCopyOption.REPLACE_EXISTING)
            val passwordChars = DEFAULT_TRUSTSTORE_PASSWORD.toCharArray()
            val keyStore = KeyStore.getInstance(KeyStore.getDefaultType())
            Files.newInputStream(tempFile).use { input ->
                keyStore.load(input, passwordChars)
            }

            val sslContext = BipHttpClient.resolvePlatformSslContext()
            var importedAny = false
            for (origin in distinctHttpsOrigins) {
                val uri = runCatching { URI.create(origin) }.getOrNull() ?: continue
                val host = uri.host ?: continue
                val port = if (uri.port > 0) uri.port else 443
                val certs = fetchServerCertificates(sslContext, host, port)
                certs.forEachIndexed { idx, cert ->
                    val alias = "yonbip-$host-$port-$idx"
                    keyStore.setCertificateEntry(alias, cert)
                    importedAny = true
                }
            }

            if (targetExisted && distinctHttpsOrigins.isNotEmpty() && !importedAny) {
                // Offline or handshake failed during manual refresh -> keep existing cacerts rather than wiping imported certs
                return targetCacerts to false
            }

            if (importedAny) {
                Files.newOutputStream(tempFile).use { out ->
                    keyStore.store(out, passwordChars)
                }
            }
            Files.move(tempFile, targetCacerts, StandardCopyOption.REPLACE_EXISTING)
            return targetCacerts to true
        } finally {
            Files.deleteIfExists(tempFile)
        }
    }

    private fun fetchServerCertificates(
        sslContext: javax.net.ssl.SSLContext,
        host: String,
        port: Int
    ): List<X509Certificate> {
        return try {
            (sslContext.socketFactory.createSocket(host, port) as SSLSocket).use { socket ->
                socket.soTimeout = 10_000
                socket.startHandshake()
                socket.session.peerCertificates.filterIsInstance<X509Certificate>()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}
