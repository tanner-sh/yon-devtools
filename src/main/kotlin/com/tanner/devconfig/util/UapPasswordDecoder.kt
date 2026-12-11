package com.tanner.devconfig.util

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.HexFormat
import java.util.Properties
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure built-in read-only UAP/NC/NCC/YonBIP (Classic) datasource password decoder.
 *
 * Security boundary: passive `prop.xml` loading inside the IDE process NEVER loads or executes
 * external bytecode/JARs from the configured NC Home directory:
 * - Tier 1A (`#` + Hex): Pure-JDK `AES/CBC/PKCS5Padding` reading `ierp/bin/key.properties` safely.
 * - Tier 1B (`[a-p]{16,}`): Pure-Kotlin classic DES (`1231234234L`).
 * - Fallback: Graceful non-throwing degradation (`decoded = false`, [Tier.UNDECODED]) so the UI
 *   loads normally and falls back to user-entered / `PasswordSafe`-cached credentials.
 */
object UapPasswordDecoder {

    private val AES_IV = IvParameterSpec("1234567890123456".toByteArray(StandardCharsets.UTF_8))
    private const val AES_TRANSFORMATION = "AES/CBC/PKCS5Padding"
    private const val AES_PREFIX = "#"
    private val HEX_REGEX = Regex("^[0-9a-fA-F]+$")

    enum class Tier {
        PLAIN,
        BUILTIN_AES,
        BUILTIN_DES,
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

        // 2. Classic '[a-p]{16,}' DES (coexists safely even if key.properties is also present on disk)
        if (UapDesCodec.isClassicDesCipher(cipherText)) {
            val desPlain = runCatching { UapDesCodec.decode(cipherText) }.getOrNull()
            if (desPlain != null) {
                return DecodeResult(desPlain, decoded = true, tier = Tier.BUILTIN_DES)
            }
        }

        // 3. Graceful degradation: never execute untrusted Home JARs in-process and never crash prop.xml loading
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
        return runCatching {
            val keyFile = Path.of(ncHome).toAbsolutePath().normalize()
                .resolve("ierp").resolve("bin").resolve("key.properties")
            if (!Files.isRegularFile(keyFile)) {
                return@runCatching null
            }
            val properties = Properties()
            Files.newInputStream(keyFile).use { input -> properties.load(input) }
            properties.getProperty("secret_key")?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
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
        return runCatching {
            val keyHex = queryAesKey(homePath) ?: return@runCatching null
            if ((keyHex.length and 1) != 0 || !HEX_REGEX.matches(keyHex)) {
                return@runCatching null
            }
            val keyBytes = HexFormat.of().parseHex(keyHex)
            val cipherBytes = HexFormat.of().parseHex(cipherText.substring(1))
            val cipher = Cipher.getInstance(AES_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), AES_IV)
            String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8)
        }.getOrNull()
    }
}
