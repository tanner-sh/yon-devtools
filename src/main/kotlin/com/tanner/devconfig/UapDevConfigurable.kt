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
        const val CONFIGURABLE_ID: String = "com.tanner.uap.configurable"
        const val DISPLAY_NAME: String = "UAP / NCC"
    }

    private var configPanel: UapDevConfigPanel? = null
    private var skipInitialReset: Boolean = false

    override fun getId(): String = CONFIGURABLE_ID

    override fun getDisplayName(): String = DISPLAY_NAME

    override fun createComponent(): JComponent {
        val panel = UapDevConfigPanel(project, embeddedInSettings = true)
        configPanel = panel
        skipInitialReset = true
        return panel.component
    }

    override fun isModified(): Boolean = configPanel?.isModified() == true

    @Throws(ConfigurationException::class)
    override fun apply() {
        skipInitialReset = false
        configPanel?.applyFromConfigurable()
        project.getUserData(com.tanner.ui.EnvironmentWidget.KEY)?.refresh()
    }

    override fun reset() {
        if (skipInitialReset) {
            skipInitialReset = false
            return
        }
        configPanel?.reset()
    }

    override fun disposeUIResources() {
        skipInitialReset = false
        configPanel?.let { Disposer.dispose(it) }
        configPanel = null
    }
}
