package com.tanner.devconfig

import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import javax.swing.JComponent

class UapDevConfigurable(private val project: Project) : SearchableConfigurable {

    companion object {
        const val CONFIGURABLE_ID: String = "com.tanner.devconfig.configurable"
        const val DISPLAY_NAME: String = "UAP Dev"
    }

    private var embeddedView: DevConfigDialog? = null

    override fun getId(): String = CONFIGURABLE_ID

    override fun getDisplayName(): String = DISPLAY_NAME

    override fun createComponent(): JComponent {
        val view = DevConfigDialog(project, embeddedInSettings = true)
        embeddedView = view
        return view.embeddedComponent()
    }

    override fun isModified(): Boolean = embeddedView?.isSettingsModified() == true

    @Throws(ConfigurationException::class)
    override fun apply() {
        embeddedView?.applySettingsFromConfigurable()
    }

    override fun reset() {
        embeddedView?.resetSettingsFromConfigurable()
    }

    override fun disposeUIResources() {
        embeddedView?.close(DialogWrapper.CANCEL_EXIT_CODE)
        embeddedView = null
    }
}
