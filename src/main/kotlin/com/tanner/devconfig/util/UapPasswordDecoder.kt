package com.tanner.devconfig.util

import java.io.IOException
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.HexFormat
import java.util.Properties
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Three-tier read-only UAP/NC/NCC/YonBIP (Classic) datasource password decoder.
 *
 * All `prop.xml` mutations are delegated to the NC Home's native `sysConfig`, so the plugin never
 * encrypts passwords or writes key files:
 * - Tier 1: Fingerprint-routed pure-Kotlin decoders (`#` + Hex -> `ierp/bin/key.properties` AES; `[a-p]{16,}` -> classic DES).
 * - Tier 2: Isolated short-lived `URLClassLoader` reflection into the NC Home's own `external/lib/basic.jar`
 *   (`nc.vo.framework.rsa.Encode`) or `modules/iuap/lib/sagas-encrypt*.jar` (`DataSourcePasswordEncodeUtil`) for
 *   customer-patched ciphers / custom keys / national crypto patches.
 * - Tier 3: Graceful non-throwing fallback (`decoded = false`) so the UI never fails to load `prop.xml` and can
 *   fall back to user-supplied / `PasswordSafe`-cached credentials.
 */
object UapPasswordDecoder {

    private val AES_IV = IvParameterSpec("1234567890123456".toByteArray(StandardCharsets.UTF_8))
    private const val AES_TRANSFORMATION = "AES/CBC/PKCS5Padding"
    private const val AES_PREFIX = "#"
    private const val SAGAS_PREFIX = "native"
    private val HEX_REGEX = Regex("^[0-9a-fA-F]+$")

    enum class Tier {
        PLAIN,
        BUILTIN_AES,
        BUILTIN_DES,
        HOME_JAR_REFLECTION,
        UNDECODED
    }

    data class DecodeResult(
        val plainText: String,
        val decoded: Boolean,
        val tier: Tier
    )

    @JvmStatic
    fun decode(cipherText: String?, isEncode: Boolean, homePath: String?): DecodeResult {
        if (cipherText == null) {
            return DecodeResult("", decoded = true, tier = Tier.PLAIN)
        }
        if (!isEncode || cipherText.isEmpty()) {
            return DecodeResult(cipherText, decoded = true, tier = Tier.PLAIN)
        }

        // 1. '#' + even-length Hex -> per-home ierp/bin/key.properties AES
        if (isAesHexCipher(cipherText)) {
            val aesPlain = tryDecodeBuiltinAes(cipherText, homePath)
            if (aesPlain != null) {
                return DecodeResult(aesPlain, decoded = true, tier = Tier.BUILTIN_AES)
            }
        }

        // 2. If Home carries its own security JARs (e.g. patched Encode key/algorithm or sagas-encrypt),
        //    prefer the Home's own decoder first so custom-key '[a-p]' patches decode accurately.
        val reflected = tryDecodeViaHomeJars(cipherText, homePath)
        if (reflected != null) {
            return DecodeResult(reflected, decoded = true, tier = Tier.HOME_JAR_REFLECTION)
        }

        // 3. Classic '[a-p]{16,}' DES (works even when basic.jar is absent, e.g. stripped homes or test fixtures,
        //    and coexists safely even if key.properties is also present on disk).
        if (UapDesCodec.isClassicDesCipher(cipherText)) {
            val desPlain = runCatching { UapDesCodec.decode(cipherText) }.getOrNull()
            if (desPlain != null) {
                return DecodeResult(desPlain, decoded = true, tier = Tier.BUILTIN_DES)
            }
        }

        // 4. Graceful degradation: never crash prop.xml loading
        return DecodeResult("", decoded = false, tier = Tier.UNDECODED)
    }

    @JvmStatic
    fun decodePassword(cipherText: String?, homePath: String?): String? {
        if (cipherText == null) return null
        if (cipherText.isEmpty()) return ""
        val result = decode(cipherText, isEncode = true, homePath = homePath)
        return if (result.decoded) result.plainText else ""
    }

    @JvmStatic
    fun queryAesKey(ncHome: String?): String? {
        if (ncHome.isNullOrBlank()) {
            return null
        }
        val keyFile = Path.of(ncHome).toAbsolutePath().normalize()
            .resolve("ierp").resolve("bin").resolve("key.properties")
        if (!Files.isRegularFile(keyFile)) {
            return null
        }
        val properties = Properties()
        try {
            Files.newInputStream(keyFile).use { input -> properties.load(input) }
        } catch (_: IOException) {
            return null
        }
        return properties.getProperty("secret_key")?.trim()?.takeIf { it.isNotEmpty() }
    }

    @JvmStatic
    fun isAesHexCipher(text: String?): Boolean {
        if (text.isNullOrEmpty() || !text.startsWith(AES_PREFIX) || text.length <= 1) {
            return false
        }
        val hexPart = text.substring(1)
        return (hexPart.length and 1) == 0 && HEX_REGEX.matches(hexPart)
    }

    private fun tryDecodeBuiltinAes(cipherText: String, homePath: String?): String? {
        val keyHex = queryAesKey(homePath) ?: return null
        if ((keyHex.length and 1) != 0 || !HEX_REGEX.matches(keyHex)) {
            return null
        }
        return runCatching {
            val keyBytes = HexFormat.of().parseHex(keyHex)
            val cipherBytes = HexFormat.of().parseHex(cipherText.substring(1))
            val cipher = Cipher.getInstance(AES_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), AES_IV)
            String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8)
        }.getOrNull()
    }

    private fun tryDecodeViaHomeJars(cipherText: String, homePath: String?): String? {
        if (homePath.isNullOrBlank()) {
            return null
        }
        val homeDir = runCatching { Path.of(homePath).toAbsolutePath().normalize() }.getOrNull() ?: return null
        if (!Files.isDirectory(homeDir)) {
            return null
        }

        // Variant A: sagas-encrypt ('native' prefix)
        if (cipherText.startsWith(SAGAS_PREFIX)) {
            val sagasPlain = tryDecodeWithSagasJar(homeDir, cipherText)
            if (sagasPlain != null) {
                return sagasPlain
            }
        }

        // Variant B: NC Home's external/lib/basic.jar -> nc.vo.framework.rsa.Encode.decode(String)
        val basicJar = homeDir.resolve("external").resolve("lib").resolve("basic.jar")
        if (!Files.isRegularFile(basicJar)) {
            return null
        }

        val jarPaths = ArrayList<Path>(4)
        jarPaths.add(basicJar)
        val cnytiruces = homeDir.resolve("lib").resolve("cnytiruces.jar")
        if (Files.isRegularFile(cnytiruces)) {
            jarPaths.add(cnytiruces)
        }
        val extLibDir = homeDir.resolve("external").resolve("lib")
        if (Files.isDirectory(extLibDir)) {
            runCatching {
                Files.newDirectoryStream(extLibDir, "bcprov*.jar").use { stream ->
                    stream.forEach { jarPaths.add(it) }
                }
            }
        }

        return runCatching {
            val urls = jarPaths.map { it.toUri().toURL() }.toTypedArray()
            URLClassLoader(urls, ClassLoader.getPlatformClassLoader()).use { loader ->
                val encodeClass = Class.forName("nc.vo.framework.rsa.Encode", true, loader)
                val instance = encodeClass.getDeclaredConstructor().newInstance()
                val decodeMethod = encodeClass.getMethod("decode", String::class.java)
                val decoded = decodeMethod.invoke(instance, cipherText) as? String ?: return@use null
                // Standard NC Encode.decode returns "" when input length < 16 or unaligned because `length / 16 == 0`.
                // Treat empty output on non-classic-DES non-empty input as undecoded so garbage doesn't silently pass.
                if (decoded.isEmpty() && !UapDesCodec.isClassicDesCipher(cipherText)) {
                    null
                } else {
                    decoded
                }
            }
        }.getOrNull()
    }

    private fun tryDecodeWithSagasJar(homeDir: Path, cipherText: String): String? {
        val iuapLib = homeDir.resolve("modules").resolve("iuap").resolve("lib")
        if (!Files.isDirectory(iuapLib)) {
            return null
        }
        val sagasJars = ArrayList<Path>()
        runCatching {
            Files.newDirectoryStream(iuapLib, "sagas-encrypt*.jar").use { stream ->
                stream.forEach { sagasJars.add(it) }
            }
        }
        if (sagasJars.isEmpty()) {
            return null
        }
        return runCatching {
            val urls = sagasJars.map { it.toUri().toURL() }.toTypedArray()
            URLClassLoader(urls, ClassLoader.getPlatformClassLoader()).use { loader ->
                val utilClass = Class.forName("com.yonyou.encrypt.DataSourcePasswordEncodeUtil", true, loader)
                val decodeMethod = utilClass.getMethod("decode", String::class.java)
                val decoded = decodeMethod.invoke(null, cipherText) as? String
                decoded?.takeIf { it.isNotEmpty() }
            }
        }.getOrNull()
    }
}
