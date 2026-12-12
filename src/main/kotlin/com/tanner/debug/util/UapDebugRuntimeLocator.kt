package com.tanner.debug.util

import com.intellij.openapi.application.PathManager
import com.tanner.base.BusinessException
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Extracts and caches the plugin-bundled Java 8 `uap-debug-runtime.jar` inside IntelliJ's
 * system cache directory so local UAP server debug runs never write into NC Home or the project.
 */
object UapDebugRuntimeLocator {

    private const val BUNDLED_RESOURCE_PATH = "/runtime/uap-debug-runtime.jar"
    const val BOOTSTRAP_MAIN_CLASS = "com.tanner.uap.runtime.UapDebugBootstrapMain"
    const val PROP_DELEGATE_APPS = "yon.uap.debug.delegateApps"
    const val PROP_HOME = "yon.uap.debug.home"
    const val PROP_TARGET_MAIN = "yon.uap.debug.targetMainClass"

    @Volatile
    private var cachedJarPath: Path? = null

    @JvmStatic
    @Throws(BusinessException::class)
    fun resolveRuntimeJar(): Path {
        val existing = cachedJarPath
        if (existing != null && Files.isRegularFile(existing)) {
            return existing
        }
        val cacheDir = Path.of(PathManager.getSystemPath(), "yon-devtools", "runtime")
        val resolved = extractRuntimeJarTo(cacheDir)
        cachedJarPath = resolved
        return resolved
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun extractRuntimeJarTo(targetDir: Path): Path {
        val bytes = readBundledRuntimeBytes()
        val digest = sha256Prefix(bytes, 16)
        val targetJar = targetDir.resolve("uap-debug-runtime-$digest.jar")
        if (Files.isRegularFile(targetJar) && Files.size(targetJar) == bytes.size.toLong()) {
            return targetJar
        }
        try {
            Files.createDirectories(targetDir)
            val tmpFile = Files.createTempFile(targetDir, "uap-debug-runtime-", ".tmp")
            try {
                Files.write(tmpFile, bytes)
                try {
                    Files.move(tmpFile, targetJar, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: IOException) {
                    Files.move(tmpFile, targetJar, StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(tmpFile)
            }
            return targetJar
        } catch (e: IOException) {
            throw BusinessException("提取 UAP 零侵入调试运行时失败: ${e.message}", e)
        }
    }

    private fun readBundledRuntimeBytes(): ByteArray {
        val stream: InputStream = UapDebugRuntimeLocator::class.java.getResourceAsStream(BUNDLED_RESOURCE_PATH)
            ?: throw BusinessException("未找到内置 UAP 调试运行时资源: $BUNDLED_RESOURCE_PATH")
        stream.use { input ->
            return input.readBytes()
        }
    }

    private fun sha256Prefix(bytes: ByteArray, hexChars: Int): String {
        val md = MessageDigest.getInstance("SHA-256")
        val hash = md.digest(bytes)
        val sb = StringBuilder(hash.size * 2)
        for (b in hash) {
            val v = b.toInt() and 0xFF
            if (v < 0x10) sb.append('0')
            sb.append(Integer.toHexString(v))
        }
        return sb.substring(0, minOf(hexChars, sb.length))
    }
}
