package com.tanner.base

import com.intellij.openapi.util.text.StringUtil
import com.tanner.devconfig.util.AESEncode
import com.tanner.devconfig.util.Encode
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.Locale
import java.util.Properties
import java.util.regex.Pattern

object UapUtil {

    private val encode = Encode()

    /**
     * 根据home获取home版本
     *
     * @param ncHomePath ncHomePath
     * @return String
     */
    @JvmStatic
    fun getUapVersion(ncHomePath: String?): String? {
        val ncscriptPath = ncHomePath + File.separator + "ncscript"
        var versionFile = File(ncscriptPath, "uapServer" + File.separator + "setup.ini")
        if (!versionFile.exists()) {
            versionFile = File(ncscriptPath, "uap" + File.separator + "setup.ini")
            if (!versionFile.exists()) {
                return "unknown"
            }
        }
        val properties = Properties()
        // 读
        try {
            FileInputStream(versionFile).use { fis -> properties.load(fis) }
        } catch (e: IOException) {
            return null
        }
        val rawVersion = properties["version"] as String?
        if (rawVersion == null || StringUtil.isEmptyOrSpaces(rawVersion)) {
            return "unknown"
        }
        var version = rawVersion.replace(Regex("\\s+"), "").lowercase(Locale.getDefault())
        version = version.replace(Regex("\\."), "")
        if (Pattern.matches("[0-9].*", version)) {
            return "nc" + version.substring(0, 2)
        } else if (version.startsWith("nccloud")) {
            if (version.length >= 13) {
                version = version.substring(0, 7) + version.substring(9, 13)
            }
            return version.replace("nccloud", "ncc")
        }
        return version
    }

    /**
     * 解密数据源密码
     *
     * @param homePath homePath
     * @param text     text
     * @return String
     */
    @JvmStatic
    fun decodeDbPwd(text: String?, homePath: String?): String? {
        val propFile = File(homePath, "/ierp/bin/key.properties")
        return if (propFile.exists()) {
            AESEncode.decrypt(text, homePath)
        } else {
            encode.decode(text)
        }
    }

    /**
     * 加密数据源密码
     *
     * @param homePath homePath
     * @param text     text
     * @return String
     */
    @JvmStatic
    fun encodeDbPwd(text: String?, homePath: String?): String? {
        val propFile = File(homePath, "/ierp/bin/key.properties")
        return if (propFile.exists()) {
            AESEncode.encrypt(text, homePath)
        } else {
            encode.encode(text)
        }
    }
}
