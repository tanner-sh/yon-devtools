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
        val state = BipProjectSettings.getInstance(project).state
        val currentAk = state.accessKey.trim()
        if (currentAk.isNotEmpty()) {
            return getAccessSecretForKey(project, currentAk)
        }
        val defaultCreds = PasswordSafe.instance.get(attributes(project, "accessSecret"))
        val defaultSk = defaultCreds?.getPasswordAsString().orEmpty().trim()
        val defaultUserAk = defaultCreds?.userName.orEmpty().trim()
        if (defaultSk.isNotEmpty() && (defaultUserAk.isEmpty() || defaultUserAk == "ak")) {
            return defaultSk
        }
        return ""
    }

    /**
     * Synchronizes ONLY the project default `"accessSecret"` slot to match [accessKey]'s own stored secret
     * (or clears the default slot if [accessKey] has no secret yet), without ever overwriting [accessKey]'s
     * existing keyed record or deleting any previous AK's keyed record.
     */
    @JvmStatic
    fun bindDefaultAccessSecretToKey(project: Project, accessKey: String) {
        val cleanAk = accessKey.trim()
        val defaultAttr = attributes(project, "accessSecret")
        if (cleanAk.isEmpty()) {
            PasswordSafe.instance.set(defaultAttr, null)
            return
        }
        val ownSecret = getAccessSecretForKey(project, cleanAk).trim()
        if (ownSecret.isNotEmpty()) {
            PasswordSafe.instance.set(defaultAttr, Credentials(cleanAk, ownSecret))
        } else {
            PasswordSafe.instance.set(defaultAttr, null)
        }
    }

    @JvmStatic
    fun setAccessSecret(project: Project, accessKey: String, accessSecret: String) {
        val attr = attributes(project, "accessSecret")
        val cleanAk = accessKey.trim()
        val cleanSk = accessSecret.trim()
        if (cleanSk.isEmpty()) {
            val existingDefaultUser = PasswordSafe.instance.get(attr)?.userName.orEmpty().trim()
            if (cleanAk.isEmpty() || existingDefaultUser.isEmpty() || existingDefaultUser == "ak" || existingDefaultUser == cleanAk) {
                PasswordSafe.instance.set(attr, null)
            }
            if (cleanAk.isNotEmpty()) {
                PasswordSafe.instance.set(attributes(project, "accessSecret.key.$cleanAk"), null)
            }
        } else {
            PasswordSafe.instance.set(attr, Credentials(cleanAk.ifEmpty { "ak" }, cleanSk))
            if (cleanAk.isNotEmpty()) {
                PasswordSafe.instance.set(attributes(project, "accessSecret.key.$cleanAk"), Credentials(cleanAk, cleanSk))
            }
        }
    }

    /**
     * Persists an `(accessKey, accessSecret)` pair keyed by [accessKey] so individual YPR discs using a distinct AK/SK
     * do not collide with or get mismatched against the project-level default AK/SK.
     * Verifies PasswordSafe read-back before returning `true` so callers only scrub disk files after storage succeeds.
     */
    @JvmStatic
    fun setAccessSecretForKey(project: Project, accessKey: String, accessSecret: String): Boolean {
        val cleanAk = accessKey.trim()
        val cleanSk = accessSecret.trim()
        return try {
            if (cleanAk.isNotEmpty()) {
                val keyedAttr = attributes(project, "accessSecret.key.$cleanAk")
                if (cleanSk.isEmpty()) {
                    PasswordSafe.instance.set(keyedAttr, null)
                } else {
                    PasswordSafe.instance.set(keyedAttr, Credentials(cleanAk, cleanSk))
                    if (PasswordSafe.instance.getPassword(keyedAttr).orEmpty().trim() != cleanSk) {
                        return false
                    }
                }
            }
            val projectAk = runCatching {
                BipProjectSettings.getInstance(project).state.accessKey.trim()
            }.getOrDefault("")
            if (cleanAk.isEmpty() || (projectAk.isNotEmpty() && projectAk == cleanAk)) {
                val defaultAttr = attributes(project, "accessSecret")
                if (cleanSk.isEmpty()) {
                    PasswordSafe.instance.set(defaultAttr, null)
                } else {
                    PasswordSafe.instance.set(defaultAttr, Credentials(cleanAk.ifEmpty { "ak" }, cleanSk))
                    if (PasswordSafe.instance.getPassword(defaultAttr).orEmpty().trim() != cleanSk) {
                        return false
                    }
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    @JvmStatic
    @JvmOverloads
    fun getAccessSecretForKey(project: Project, accessKey: String? = null): String {
        val cleanAk = accessKey?.trim().orEmpty()
        if (cleanAk.isEmpty()) {
            return getAccessSecret(project)
        }
        val keyed = PasswordSafe.instance.getPassword(attributes(project, "accessSecret.key.$cleanAk")).orEmpty().trim()
        if (keyed.isNotEmpty()) {
            return keyed
        }
        val defaultCreds = PasswordSafe.instance.get(attributes(project, "accessSecret"))
        val defaultSk = defaultCreds?.getPasswordAsString().orEmpty().trim()
        val defaultUserAk = defaultCreds?.userName.orEmpty().trim()
        val projectAk = runCatching {
            BipProjectSettings.getInstance(project).state.accessKey.trim()
        }.getOrDefault("")
        val defaultBoundToRequestedAk = defaultUserAk == cleanAk ||
            ((defaultUserAk.isEmpty() || defaultUserAk == "ak") && projectAk.isNotEmpty() && projectAk == cleanAk)
        if (defaultSk.isNotEmpty() && defaultBoundToRequestedAk) {
            return defaultSk
        }
        return ""
    }

    data class RawCookieSlotSnapshot(
        val userName: String?,
        val cookie: String
    )

    internal fun snapshotAutoSessionCookieSlot(project: Project): RawCookieSlotSnapshot? {
        val creds = PasswordSafe.instance.get(attributes(project, "sessionCookie")) ?: return null
        val cookie = creds.getPasswordAsString().orEmpty().trim()
        return if (cookie.isEmpty()) null else RawCookieSlotSnapshot(creds.userName, cookie)
    }

    internal fun restoreAutoSessionCookieSlot(project: Project, snapshot: RawCookieSlotSnapshot?) {
        val attr = attributes(project, "sessionCookie")
        if (snapshot == null || snapshot.cookie.isBlank()) {
            PasswordSafe.instance.set(attr, null)
        } else {
            val user = snapshot.userName?.takeIf { it.isNotBlank() } ?: UNSCOPED_COOKIE_USER
            PasswordSafe.instance.set(attr, Credentials(user, snapshot.cookie))
        }
    }

    internal fun snapshotManualSessionCookieSlot(project: Project): RawCookieSlotSnapshot? {
        val creds = PasswordSafe.instance.get(attributes(project, "manualSessionCookie")) ?: return null
        val cookie = creds.getPasswordAsString().orEmpty().trim()
        return if (cookie.isEmpty()) null else RawCookieSlotSnapshot(creds.userName, cookie)
    }

    internal fun restoreManualSessionCookieSlot(project: Project, snapshot: RawCookieSlotSnapshot?) {
        val attr = attributes(project, "manualSessionCookie")
        if (snapshot == null || snapshot.cookie.isBlank()) {
            PasswordSafe.instance.set(attr, null)
        } else {
            val user = snapshot.userName?.takeIf { it.isNotBlank() } ?: UNSCOPED_MANUAL_COOKIE_USER
            PasswordSafe.instance.set(attr, Credentials(user, snapshot.cookie))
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
            normalizeCookieOrigin(BipProjectSettings.getInstance(project).effectiveWorkbenchOrigin())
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
                normalizeCookieOrigin(BipProjectSettings.getInstance(project).effectiveWorkbenchOrigin())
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
        return CredentialAttributes(generateServiceName(SUBSYSTEM, scopeKey), null, false, true)
    }
}
