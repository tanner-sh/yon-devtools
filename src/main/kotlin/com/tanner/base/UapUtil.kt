package com.tanner.base

import com.intellij.openapi.util.text.StringUtil
import com.tanner.devconfig.util.UapPasswordDecoder
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.Locale
import java.util.Properties
import java.util.regex.Pattern

object UapUtil {

    /**
     * 根据home获取home版本
     *
     * @param ncHomePath ncHomePath
     * @return String
     */
    @JvmStatic
    fun getUapVersion(ncHomePath: String?): String? {
        if (ncHomePath.isNullOrBlank()) {
            return "unknown"
        }
        val ncscriptPath = ncHomePath + File.separator + "ncscript"
        var versionFile = File(ncscriptPath, "uapServer" + File.separator + "setup.ini")
        if (!versionFile.exists()) {
            versionFile = File(ncscriptPath, "uap" + File.separator + "setup.ini")
            if (!versionFile.exists()) {
                return "unknown"
            }
        }
        val properties = Properties()
        try {
            FileInputStream(versionFile).use { fis -> properties.load(fis) }
        } catch (_: IOException) {
            return null
        }
        val rawVersion = properties["version"] as String?
        if (rawVersion == null || StringUtil.isEmptyOrSpaces(rawVersion)) {
            return "unknown"
        }
        var version = rawVersion.replace(Regex("\\s+"), "").lowercase(Locale.getDefault())
        version = version.replace(Regex("\\."), "")
        if (Pattern.matches("[0-9].*", version)) {
            if (version.length < 2) {
                return "unknown"
            }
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
     * 只读解密数据源密码（三层渐进式解密，异常或未知密文返回空串而不中断读取）
     */
    @JvmStatic
    fun decodeDbPwd(text: String?, homePath: String?): String? =
        UapPasswordDecoder.decodePassword(text, homePath)
}
