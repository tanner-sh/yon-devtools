package com.tanner.patcher.action

import com.tanner.base.BusinessException
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32
import java.util.zip.CheckedOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 补丁包压缩工具
 */
object ZipUtil {

    private const val BUFFER = 8192

    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun toZip(exportPath: String, patchName: String, replaceExisting: Boolean = false): String {
        val sourcePath = Path.of(exportPath).toAbsolutePath().normalize()
        val zipPath = getZipPath(exportPath, patchName)
        return toZip(sourcePath, zipPath, replaceExisting)
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun getZipPath(exportPath: String, patchName: String): Path {
        val sourcePath = Path.of(exportPath).toAbsolutePath().normalize()
        val parent = sourcePath.parent ?: throw BusinessException("zip failed: invalid export path")
        val fileName = sourcePath.fileName.toString()
        val zipPath = parent.resolve(fileName + "_" + patchName + ".zip").normalize()
        if (zipPath.parent != parent) {
            throw BusinessException("zip failed: invalid patch name")
        }
        return zipPath
    }

    @JvmStatic
    @Throws(BusinessException::class)
    @JvmOverloads
    fun toZip(sourceDirectory: Path, zipPath: Path, replaceExisting: Boolean, compression: Int = -1): String {
        val sourcePath = sourceDirectory.toAbsolutePath().normalize()
        val normalizedZipPath = zipPath.toAbsolutePath().normalize()
        val file = sourcePath.toFile()
        var temporary: Path? = null
        try {
            if (Files.exists(normalizedZipPath, LinkOption.NOFOLLOW_LINKS) &&
                (!replaceExisting || !Files.isRegularFile(normalizedZipPath, LinkOption.NOFOLLOW_LINKS))
            ) {
                throw FileAlreadyExistsException(normalizedZipPath.toString())
            }
            val zipParent = normalizedZipPath.parent ?: throw BusinessException("zip failed: invalid export path")
            Files.createDirectories(zipParent)
            val tempFile = Files.createTempFile(zipParent, normalizedZipPath.fileName.toString(), ".tmp")
            temporary = tempFile
            FileOutputStream(tempFile.toFile()).use { fileOutputStream ->
                CheckedOutputStream(fileOutputStream, CRC32()).use { cos ->
                    ZipOutputStream(cos).use { out ->
                        out.setLevel(compression)
                        compress(file, out, sourcePath)
                    }
                }
            }
            if (replaceExisting) {
                try {
                    Files.move(
                        tempFile, normalizedZipPath, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING
                    )
                } catch (ignored: AtomicMoveNotSupportedException) {
                    Files.move(tempFile, normalizedZipPath, StandardCopyOption.REPLACE_EXISTING)
                }
            } else {
                Files.move(tempFile, normalizedZipPath)
            }
        } catch (e: FileAlreadyExistsException) {
            throw BusinessException("补丁路径已存在: $normalizedZipPath", e)
        } catch (e: Exception) {
            throw BusinessException("zip failed : " + e.message)
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary)
                } catch (ignored: IOException) {
                }
            }
        }
        return normalizedZipPath.toString()
    }

    @Throws(IOException::class)
    private fun compress(file: File, out: ZipOutputStream, basePath: Path) {
        /* 判断是目录还是文件 */
        if (file.isDirectory) {
            compressDirectory(file, out, basePath)
        } else {
            compressFile(file, out, basePath)
        }
    }

    /**
     * 压缩目录
     *
     * @param dir      dir
     * @param out      out
     * @param basePath basePath
     */
    @Throws(IOException::class)
    private fun compressDirectory(dir: File, out: ZipOutputStream, basePath: Path) {
        if (!dir.exists()) {
            return
        }
        val files = dir.listFiles()
        if (files != null) {
            for (file in files) {
                /* 递归 */
                compress(file, out, basePath)
            }
        }
    }

    /**
     * 压缩文件
     *
     * @param file     file
     * @param out      out
     * @param basePath basePath
     */
    @Throws(IOException::class)
    private fun compressFile(file: File, out: ZipOutputStream, basePath: Path) {
        if (!file.exists()) {
            return
        }
        BufferedInputStream(FileInputStream(file)).use { bis ->
            val filePath = basePath.relativize(file.toPath().toAbsolutePath().normalize())
                .toString().replace(File.separatorChar, '/')
            val entry = ZipEntry(filePath)
            out.putNextEntry(entry)
            val data = ByteArray(BUFFER)
            var count: Int
            while (bis.read(data, 0, BUFFER).also { count = it } != -1) {
                out.write(data, 0, count)
            }
            out.closeEntry()
        }
    }
}
