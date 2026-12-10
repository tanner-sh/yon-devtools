package com.tanner.devconfig

import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import javax.swing.JComponent

/**
 * Thin IDE Settings host mounting the standalone [UapDevConfigPanel] directly (zero DialogWrapper coupling).
 */
class UapDevConfigurable(private val project: Project) : SearchableConfigurable {

    companion object {
        const val CONFIGURABLE_ID: String = "com.tanner.devconfig.configurable"
        const val DISPLAY_NAME: String = "Yon DevTools"
    }

    private var configPanel: UapDevConfigPanel? = null

    override fun getId(): String = CONFIGURABLE_ID

    override fun getDisplayName(): String = DISPLAY_NAME

    override fun createComponent(): JComponent {
        val panel = UapDevConfigPanel(project, embeddedInSettings = true)
        configPanel = panel
        return panel.component
    }

    override fun isModified(): Boolean = configPanel?.isModified() == true

    @Throws(ConfigurationException::class)
    override fun apply() {
        configPanel?.applyFromConfigurable()
    }

    override fun reset() {
        configPanel?.reset()
    }

    override fun disposeUIResources() {
        configPanel?.let { Disposer.dispose(it) }
        configPanel = null
    }
}
