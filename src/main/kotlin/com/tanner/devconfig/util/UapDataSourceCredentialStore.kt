package com.tanner.devconfig.util

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.project.Project
import java.nio.file.Path

/**
 * Stores user-entered fallback/override datasource passwords in IntelliJ's native [PasswordSafe]
 * when a custom-encrypted `prop.xml` password cannot be automatically decoded.
 * Scoped strictly by `(project, normalizedHomePath, dataSourceName)` without touching `prop.xml`.
 */
object UapDataSourceCredentialStore {

    private const val SUBSYSTEM = "yon-devtools.uap-datasource"

    @JvmStatic
    fun getSavedPassword(project: Project?, homePath: String?, dataSourceName: String?): String {
        val attr = attributes(project, homePath, dataSourceName) ?: return ""
        return runCatching {
            PasswordSafe.instance.getPassword(attr).orEmpty()
        }.getOrDefault("")
    }

    @JvmStatic
    fun setSavedPassword(project: Project?, homePath: String?, dataSourceName: String?, password: String?) {
        val attr = attributes(project, homePath, dataSourceName) ?: return
        val user = dataSourceName?.trim().orEmpty()
        runCatching {
            if (password.isNullOrEmpty()) {
                PasswordSafe.instance.set(attr, null)
            } else {
                PasswordSafe.instance.set(attr, Credentials(user, password))
            }
        }
    }

    private fun attributes(project: Project?, homePath: String?, dataSourceName: String?): CredentialAttributes? {
        val cleanHome = normalizeHomeKey(homePath)
        val cleanDs = dataSourceName?.trim().orEmpty()
        if (cleanHome.isEmpty() || cleanDs.isEmpty()) {
            return null
        }
        val projectKey = project?.locationHash ?: "global"
        val serviceName = generateServiceName(SUBSYSTEM, "$projectKey:$cleanHome:$cleanDs")
        return CredentialAttributes(serviceName, null, false, true)
    }

    private fun normalizeHomeKey(homePath: String?): String {
        val trimmed = homePath?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        return runCatching {
            Path.of(trimmed).toAbsolutePath().normalize().toString()
        }.getOrDefault(trimmed)
    }
}
