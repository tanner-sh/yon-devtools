package com.tanner.prop.entity

import java.util.regex.Matcher
import java.util.regex.Pattern

object ToolUtils {

    private const val REGEX_FLAGS = Pattern.CASE_INSENSITIVE
    private const val HOST_PATTERN = "(\\[[^]]+]|[^:/;]+)"

    private val SQL_SERVER_URL: Pattern = Pattern.compile(
        "^(.*?//)$HOST_PATTERN(?::(\\d+))?(;(?:databaseName|database)=)([^;]+)(.*)$",
        REGEX_FLAGS
    )
    private val SLASH_DATABASE_URL: Pattern = Pattern.compile(
        "^(.*?//)$HOST_PATTERN(?::(\\d+))?/([^?;]+)(.*)$",
        REGEX_FLAGS
    )
    private val ORACLE_SID_URL: Pattern = Pattern.compile(
        "^(.*?@)$HOST_PATTERN(?::(\\d+))?:([^:;/?]+)(.*)$",
        REGEX_FLAGS
    )
    private val ORACLE_SERVICE_URL: Pattern = Pattern.compile(
        "^(.*?@)$HOST_PATTERN(?::(\\d+))?/([^?;]+)(.*)$",
        REGEX_FLAGS
    )
    private val DESCRIPTION_HOST: Pattern = Pattern.compile("(?i)(\\bHOST\\s*=\\s*)([^)]+)")
    private val DESCRIPTION_PORT: Pattern = Pattern.compile("(?i)(\\bPORT\\s*=\\s*)([^)]+)")
    private val DESCRIPTION_DATABASE: Pattern = Pattern.compile("(?i)(\\b(?:SERVICE_NAME|SID)\\s*=\\s*)([^)]+)")
    private val ODBC_DB_REGEX: Pattern = Pattern.compile(".*:([^:]+)")
    private val ODBC_PREFIX_REGEX: Pattern = Pattern.compile("(.*:)([^:]+)")

    @JvmStatic
    fun isNumber(str: String): Boolean = str.matches(Regex("\\d+"))

    @JvmStatic
    fun isSnNumber(str: String): Boolean = Pattern.compile("(?m)^3\\d{7}$").matcher(str).matches()

    @JvmStatic
    fun checkIPAddress(ipAddress: String): Boolean =
        Pattern.compile(
            "(?m)^(0|[1-9]\\d?|[0-1]\\d{2}|2[0-4]\\d|25[0-5])\\." +
                "(0|[1-9]\\d?|[0-1]\\d{2}|2[0-4]\\d|25[0-5])\\." +
                "(0|[1-9]\\d?|[0-1]\\d{2}|2[0-4]\\d|25[0-5])\\." +
                "(0|[1-9]\\d?|[0-1]\\d{2}|2[0-4]\\d|25[0-5])$"
        ).matcher(ipAddress).matches()

    @JvmStatic
    fun is_2length_azAZ09(str: String): Boolean = str.matches(Regex("[YZ][A-Z0-9]"))

    @JvmStatic
    fun isChinese(str: String): Boolean = str.matches(Regex("[\\u4e00-\\u9fa5]"))

    @JvmStatic
    fun getJDBCInfo(url: String?): Array<String?> {
        val jdbc = arrayOfNulls<String>(3)
        if (url == null) {
            return jdbc
        }
        var matcher = SQL_SERVER_URL.matcher(url)
        if (matcher.matches()) {
            return parts(matcher.group(2), matcher.group(3), matcher.group(5))
        }
        matcher = SLASH_DATABASE_URL.matcher(url)
        if (matcher.matches()) {
            return parts(matcher.group(2), matcher.group(3), matcher.group(4))
        }
        matcher = ORACLE_SERVICE_URL.matcher(url)
        if (matcher.matches()) {
            return parts(matcher.group(2), matcher.group(3), matcher.group(4))
        }
        matcher = ORACLE_SID_URL.matcher(url)
        if (matcher.matches()) {
            return parts(matcher.group(2), matcher.group(3), matcher.group(4))
        }
        val hostMatcher = DESCRIPTION_HOST.matcher(url)
        val portMatcher = DESCRIPTION_PORT.matcher(url)
        val databaseMatcher = DESCRIPTION_DATABASE.matcher(url)
        if (hostMatcher.find() && portMatcher.find() && databaseMatcher.find()) {
            return parts(
                hostMatcher.group(2).trim(),
                portMatcher.group(2).trim(),
                databaseMatcher.group(2).trim()
            )
        }
        return jdbc
    }

    @JvmStatic
    fun isJDBCUrl(url: String?): Boolean =
        url != null &&
            url.regionMatches(0, "jdbc:", 0, 5, ignoreCase = true) &&
            !url.regionMatches(0, "jdbc:odbc:", 0, 10, ignoreCase = true)

    @JvmStatic
    fun getJDBCUrl(example: String?, database: String?, host: String?, port: String?): String {
        if (example == null) {
            return ""
        }
        val safeHost = host.orEmpty()
        val safeDb = database.orEmpty()
        var matcher = SQL_SERVER_URL.matcher(example)
        if (matcher.matches()) {
            return matcher.group(1) + safeHost + portPart(port, matcher.group(3)) +
                matcher.group(4) + safeDb + matcher.group(6)
        }
        matcher = SLASH_DATABASE_URL.matcher(example)
        if (matcher.matches()) {
            return matcher.group(1) + safeHost + portPart(port, matcher.group(3)) +
                "/" + safeDb + matcher.group(5)
        }
        matcher = ORACLE_SERVICE_URL.matcher(example)
        if (matcher.matches()) {
            return matcher.group(1) + safeHost + portPart(port, matcher.group(3)) +
                "/" + safeDb + matcher.group(5)
        }
        matcher = ORACLE_SID_URL.matcher(example)
        if (matcher.matches()) {
            return matcher.group(1) + safeHost + portPart(port, matcher.group(3)) +
                ":" + safeDb + matcher.group(5)
        }
        if (DESCRIPTION_HOST.matcher(example).find() &&
            DESCRIPTION_PORT.matcher(example).find() &&
            DESCRIPTION_DATABASE.matcher(example).find()
        ) {
            var result = replaceDescriptorValue(example, DESCRIPTION_HOST, host)
            var descriptorPort = port
            if (descriptorPort.isNullOrBlank()) {
                descriptorPort = getJDBCInfo(example)[1]
            }
            result = replaceDescriptorValue(result, DESCRIPTION_PORT, descriptorPort)
            return replaceDescriptorValue(result, DESCRIPTION_DATABASE, database)
        }
        return example
    }

    @JvmStatic
    fun getODBCDBName(url: String): String? {
        val matcher = ODBC_DB_REGEX.matcher(url)
        return if (matcher.find()) matcher.group(1) else null
    }

    @JvmStatic
    fun getODBCUrl(example: String, database: String?): String {
        val matcher = ODBC_PREFIX_REGEX.matcher(example)
        return if (matcher.find()) matcher.group(1) + database.orEmpty() else ""
    }

    private fun parts(host: String?, port: String?, database: String?): Array<String?> =
        arrayOf(host, port ?: "", database)

    private fun portPart(requestedPort: String?, originalPort: String?): String {
        val value = if (requestedPort.isNullOrBlank()) originalPort else requestedPort
        return if (value.isNullOrBlank()) "" else ":$value"
    }

    private fun replaceDescriptorValue(url: String, pattern: Pattern, value: String?): String {
        val matcher = pattern.matcher(url)
        if (!matcher.find()) {
            return url
        }
        return matcher.replaceFirst(Matcher.quoteReplacement(matcher.group(1) + (value ?: "")))
    }
}
