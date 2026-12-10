package com.tanner.base

import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class ConfigureFileUtil {

    /**
     * 读取输入模版
     *
     * @param fileName fileName
     * @return String
     */
    @Throws(BusinessException::class)
    fun readTemplate(fileName: String): String {
        val input = javaClass.getResourceAsStream("../../../template/$fileName")
        return readTemplate(input)
    }

    /**
     * 读取输入模板
     *
     * @param file file
     * @return String
     * @throws BusinessException BusinessException
     */
    @Throws(BusinessException::class)
    fun readTemplate(file: File): String {
        try {
            Files.newInputStream(file.toPath()).use { input ->
                return readTemplate(input)
            }
        } catch (e: IOException) {
            throw BusinessException("读取模板文件失败: $file", e)
        }
    }

    @Throws(BusinessException::class)
    private fun readTemplate(input: InputStream?): String {
        if (input == null) {
            throw BusinessException("找不到模板文件")
        }
        val tempBuilder = StringBuilder()
        try {
            input.use { stream ->
                InputStreamReader(stream, StandardCharsets.UTF_8).use { isr ->
                    BufferedReader(isr).use { br ->
                        var lineTxt = br.readLine()
                        while (lineTxt != null) {
                            tempBuilder.append(lineTxt)
                            tempBuilder.append("\r\n")
                            lineTxt = br.readLine()
                        }
                    }
                }
            }
        } catch (e: IOException) {
            throw BusinessException("读取模板内容失败", e)
        }
        return tempBuilder.toString()
    }

    /**
     * 输出文件
     *
     * @param file    file
     * @param content content
     */
    @Throws(BusinessException::class)
    fun outFile(file: File, content: String, charset: String, bomFlag: Boolean) {
        try {
            val parent = file.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw IOException("无法创建目录: " + parent.path)
            }
            Files.newOutputStream(file.toPath()).use { output ->
                if (bomFlag) {
                    output.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
                }
                val writer = OutputStreamWriter(output, charset)
                writer.write(content)
                writer.flush()
            }
        } catch (e: IOException) {
            throw BusinessException(
                "写入文件失败: " + file.path + "\n" + e.message, e
            )
        }
    }
}
