package com.tanner.bip.config

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.project.Project
import com.tanner.bip.client.BipEndpointResolver

object BipCredentialStore {

    private const val SUBSYSTEM = "yon-devtools.yonbip"
    private const val UNSCOPED_COOKIE_USER = "cookie"
    private const val UNSCOPED_MANUAL_COOKIE_USER = "manualCookie"

    @JvmStatic
    fun getAccessSecret(project: Project): String {
        val stored = PasswordSafe.instance.getPassword(attributes(project, "accessSecret")).orEmpty()
        if (stored.isNotBlank()) {
            return stored
        }
        val vsConfig = BipProjectSettings.readVsCodeYdsConfig(project) ?: return ""
        if (vsConfig.accessSecret.isBlank()) {
            return ""
        }
        val state = BipProjectSettings.getInstance(project).state
        if (state.accessKey.isBlank() || state.accessKey.trim() == vsConfig.accessKey) {
            if (state.accessKey.isBlank() && vsConfig.accessKey.isNotBlank()) {
                state.accessKey = vsConfig.accessKey
            }
            setAccessSecret(project, vsConfig.accessKey, vsConfig.accessSecret)
            return vsConfig.accessSecret
        }
        return ""
    }

    @JvmStatic
    fun setAccessSecret(project: Project, accessKey: String, accessSecret: String) {
        val attr = attributes(project, "accessSecret")
        if (accessSecret.isBlank()) {
            PasswordSafe.instance.set(attr, null)
        } else {
            PasswordSafe.instance.set(attr, Credentials(accessKey.ifBlank { "ak" }, accessSecret))
        }
    }

    @JvmStatic
    @JvmOverloads
    fun getAutoSessionCookie(project: Project, targetOriginUrl: String? = null): String =
        getOriginBoundCookie(
            project = project,
            creds = PasswordSafe.instance.get(attributes(project, "sessionCookie")),
            legacyUserMarker = UNSCOPED_COOKIE_USER,
            expectedOrigin = resolveExpectedOrigin(project, targetOriginUrl)
        )

    @JvmStatic
    @JvmOverloads
    fun setAutoSessionCookie(project: Project, cookie: String, originUrl: String? = null) {
        val attr = attributes(project, "sessionCookie")
        if (cookie.isBlank()) {
            PasswordSafe.instance.set(attr, null)
        } else {
            val boundOrigin = resolveExpectedOrigin(project, originUrl).ifEmpty { UNSCOPED_COOKIE_USER }
            PasswordSafe.instance.set(attr, Credentials(boundOrigin, cookie.trim()))
        }
    }

    @JvmStatic
    @JvmOverloads
    fun getManualSessionCookie(project: Project, targetOriginUrl: String? = null): String =
        getOriginBoundCookie(
            project = project,
            creds = PasswordSafe.instance.get(attributes(project, "manualSessionCookie")),
            legacyUserMarker = UNSCOPED_MANUAL_COOKIE_USER,
            expectedOrigin = resolveExpectedOrigin(project, targetOriginUrl)
        )

    @JvmStatic
    @JvmOverloads
    fun setManualSessionCookie(project: Project, cookie: String, originUrl: String? = null) {
        val attr = attributes(project, "manualSessionCookie")
        if (cookie.isBlank()) {
            PasswordSafe.instance.set(attr, null)
        } else {
            val boundOrigin = resolveExpectedOrigin(project, originUrl).ifEmpty { UNSCOPED_MANUAL_COOKIE_USER }
            PasswordSafe.instance.set(attr, Credentials(boundOrigin, cookie.trim()))
        }
    }

    @JvmStatic
    @JvmOverloads
    fun getSessionCookie(project: Project, targetOriginUrl: String? = null): String =
        getManualSessionCookie(project, targetOriginUrl)
            .ifBlank { getAutoSessionCookie(project, targetOriginUrl) }

    @JvmStatic
    @JvmOverloads
    fun setSessionCookie(project: Project, cookie: String, originUrl: String? = null) {
        setAutoSessionCookie(project, cookie, originUrl)
    }

    @JvmStatic
    fun matchesSavedOrigin(savedOriginUser: String?, targetOriginUrl: String?): Boolean {
        val expected = normalizeCookieOrigin(targetOriginUrl)
        if (expected.isEmpty()) return true
        val saved = normalizeCookieOrigin(savedOriginUser)
        if (saved.isEmpty()) return false
        return saved == expected
    }

    internal fun normalizeCookieOrigin(rawOriginUrl: String?): String {
        val trimmed = rawOriginUrl?.trim().orEmpty()
        if (trimmed.isEmpty() ||
            trimmed.equals(UNSCOPED_COOKIE_USER, ignoreCase = true) ||
            trimmed.equals(UNSCOPED_MANUAL_COOKIE_USER, ignoreCase = true)
        ) {
            return ""
        }
        return BipEndpointResolver.normalizeOrigin(trimmed).lowercase()
    }

    private fun resolveExpectedOrigin(project: Project, explicitOriginUrl: String?): String {
        val explicit = normalizeCookieOrigin(explicitOriginUrl)
        if (explicit.isNotEmpty()) return explicit
        return runCatching {
            normalizeCookieOrigin(BipProjectSettings.getInstance(project).effectiveWorkbenchOrigin(project))
        }.getOrDefault("")
    }

    private fun getOriginBoundCookie(
        project: Project,
        creds: Credentials?,
        legacyUserMarker: String,
        expectedOrigin: String
    ): String {
        if (creds == null) return ""
        val cookie = creds.getPasswordAsString().orEmpty().trim()
        if (cookie.isEmpty()) return ""
        val rawUser = creds.userName.orEmpty().trim()
        if (expectedOrigin.isEmpty()) {
            return cookie
        }
        if (rawUser.isEmpty() || rawUser.equals(legacyUserMarker, ignoreCase = true)) {
            val configuredProjectOrigin = runCatching {
                normalizeCookieOrigin(BipProjectSettings.getInstance(project).effectiveWorkbenchOrigin(project))
            }.getOrDefault("")
            // Allow unscoped cookies only when the project itself has no configured workbenchUrl (e.g. unit test fixtures);
            // once a workbenchUrl is configured on the project, cookies must match their bound origin.
            return if (configuredProjectOrigin.isEmpty()) cookie else ""
        }
        return if (matchesSavedOrigin(rawUser, expectedOrigin)) cookie else ""
    }

    @JvmStatic
    fun getMavenRepoCredentials(project: Project): Pair<String, String>? {
        val creds = PasswordSafe.instance.get(attributes(project, "mavenRepo")) ?: return null
        val user = creds.userName.orEmpty().trim()
        val pass = creds.getPasswordAsString().orEmpty()
        return if (user.isNotEmpty() || pass.isNotEmpty()) user to pass else null
    }

    @JvmStatic
    fun setMavenRepoCredentials(project: Project, username: String, password: String) {
        val attr = attributes(project, "mavenRepo")
        if (username.isBlank() && password.isBlank()) {
            PasswordSafe.instance.set(attr, null)
        } else {
            PasswordSafe.instance.set(attr, Credentials(username.trim(), password))
        }
    }

    private fun attributes(project: Project, slot: String): CredentialAttributes {
        val scopeKey = "${project.locationHash}.$slot"
        return CredentialAttributesFactory.create(generateServiceName(SUBSYSTEM, scopeKey))
    }
}
