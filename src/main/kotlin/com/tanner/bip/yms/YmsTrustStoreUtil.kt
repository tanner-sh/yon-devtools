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

            val existingKeyStore = if (targetExisted) {
                runCatching {
                    KeyStore.getInstance(KeyStore.getDefaultType()).also { existing ->
                        Files.newInputStream(targetCacerts).use { input ->
                            existing.load(input, passwordChars)
                        }
                    }
                }.getOrNull()
            } else {
                null
            }

            val sslContext = BipHttpClient.resolvePlatformSslContext()
            val importedLiveAny = mergeRefreshedCertificatesIntoKeyStore(
                targetKeyStore = keyStore,
                existingTargetKeyStore = existingKeyStore,
                httpsOrigins = distinctHttpsOrigins
            ) { host, port ->
                fetchServerCertificates(sslContext, host, port)
            }

            if (targetExisted && distinctHttpsOrigins.isNotEmpty() && !importedLiveAny) {
                // Offline or handshake failed for ALL endpoints during manual refresh -> keep existing cacerts untouched
                return targetCacerts to false
            }

            if (importedLiveAny || existingKeyStore != null) {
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

    /**
     * Imports live server certificates for each configured HTTPS origin into [targetKeyStore].
     * If a configured endpoint fails handshake during a refresh while [existingTargetKeyStore] already holds
     * previously trusted `yonbip-<host>-<port>-*` certificates for that endpoint (or user-imported custom aliases),
     * preserves those existing entries so a partial refresh never drops another endpoint's private certificate.
     *
     * @return `true` if at least one live server certificate was fetched and imported.
     */
    @JvmStatic
    fun mergeRefreshedCertificatesIntoKeyStore(
        targetKeyStore: KeyStore,
        existingTargetKeyStore: KeyStore?,
        httpsOrigins: List<String>,
        certFetcher: (host: String, port: Int) -> List<X509Certificate>
    ): Boolean {
        var importedLiveAny = false
        for (origin in httpsOrigins) {
            val uri = runCatching { URI.create(origin.trim()) }.getOrNull() ?: continue
            val host = uri.host?.takeIf { it.isNotBlank() } ?: continue
            val port = if (uri.port > 0) uri.port else 443
            val aliasPrefix = "yonbip-$host-$port-"
            val certs = certFetcher(host, port)
            if (certs.isNotEmpty()) {
                certs.forEachIndexed { idx, cert ->
                    targetKeyStore.setCertificateEntry("$aliasPrefix$idx", cert)
                    importedLiveAny = true
                }
            } else if (existingTargetKeyStore != null) {
                val aliases = existingTargetKeyStore.aliases()
                while (aliases.hasMoreElements()) {
                    val alias = aliases.nextElement()
                    if (alias.startsWith(aliasPrefix, ignoreCase = true) && existingTargetKeyStore.isCertificateEntry(alias)) {
                        val prevCert = existingTargetKeyStore.getCertificate(alias)
                        if (prevCert != null) {
                            targetKeyStore.setCertificateEntry(alias, prevCert)
                        }
                    }
                }
            }
        }
        // Also preserve any non-yonbip custom certificates manually added by the user to <ymsHome>/cacerts
        if (existingTargetKeyStore != null) {
            val aliases = existingTargetKeyStore.aliases()
            while (aliases.hasMoreElements()) {
                val alias = aliases.nextElement()
                if (!alias.startsWith("yonbip-", ignoreCase = true) &&
                    !targetKeyStore.containsAlias(alias) &&
                    existingTargetKeyStore.isCertificateEntry(alias)
                ) {
                    val customCert = existingTargetKeyStore.getCertificate(alias)
                    if (customCert != null) {
                        targetKeyStore.setCertificateEntry(alias, customCert)
                    }
                }
            }
        }
        return importedLiveAny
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
