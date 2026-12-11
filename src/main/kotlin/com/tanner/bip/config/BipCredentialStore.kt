package com.tanner.bip.config

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.project.Project

object BipCredentialStore {

    private const val SUBSYSTEM = "yon-devtools.yonbip"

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
    fun getAutoSessionCookie(project: Project): String =
        PasswordSafe.instance.getPassword(attributes(project, "sessionCookie")).orEmpty()

    @JvmStatic
    fun setAutoSessionCookie(project: Project, cookie: String) {
        val attr = attributes(project, "sessionCookie")
        if (cookie.isBlank()) {
            PasswordSafe.instance.set(attr, null)
        } else {
            PasswordSafe.instance.set(attr, Credentials("cookie", cookie.trim()))
        }
    }

    @JvmStatic
    fun getManualSessionCookie(project: Project): String =
        PasswordSafe.instance.getPassword(attributes(project, "manualSessionCookie")).orEmpty()

    @JvmStatic
    fun setManualSessionCookie(project: Project, cookie: String) {
        val attr = attributes(project, "manualSessionCookie")
        if (cookie.isBlank()) {
            PasswordSafe.instance.set(attr, null)
        } else {
            PasswordSafe.instance.set(attr, Credentials("manualCookie", cookie.trim()))
        }
    }

    @JvmStatic
    fun getSessionCookie(project: Project): String =
        getManualSessionCookie(project).ifBlank { getAutoSessionCookie(project) }

    @JvmStatic
    fun setSessionCookie(project: Project, cookie: String) {
        setAutoSessionCookie(project, cookie)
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
