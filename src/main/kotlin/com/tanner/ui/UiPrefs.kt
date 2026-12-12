package com.tanner.ui

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.project.Project

/** Workspace-local UI choices only. Never store credentials or destructive confirmations. */
class UiPrefs(project: Project?, section: String) {
    private val store = project?.let { PropertiesComponent.getInstance(it) }
    private val prefix = "yon.devtools.$section."

    operator fun get(key: String): String = store?.getValue(prefix + key).orEmpty()
    operator fun set(key: String, value: Any) {
        store?.setValue(prefix + key, value.toString().ifBlank { null })
    }

    fun flag(key: String, default: Boolean = false) = get(key).toBooleanStrictOrNull() ?: default
}
