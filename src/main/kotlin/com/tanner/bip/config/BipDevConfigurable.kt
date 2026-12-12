package com.tanner.bip.config

import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import javax.swing.JComponent

class BipDevConfigurable(private val project: Project) : SearchableConfigurable {

    companion object {
        const val CONFIGURABLE_ID: String = "com.tanner.bip.config.configurable"
        const val DISPLAY_NAME: String = "YonBIP 旗舰版"
    }

    private var panel: BipConfigPanel? = null

    override fun getId(): String = CONFIGURABLE_ID

    override fun getDisplayName(): String = DISPLAY_NAME

    override fun createComponent(): JComponent {
        val created = BipConfigPanel(project)
        panel = created
        return created.component
    }

    override fun isModified(): Boolean = panel?.isModified() == true

    @Throws(ConfigurationException::class)
    override fun apply() {
        panel?.apply()
        project.getUserData(com.tanner.ui.EnvironmentWidget.KEY)?.refresh()
    }

    override fun reset() {
        panel?.reset()
    }

    override fun getPreferredFocusedComponent(): JComponent? = panel?.preferredFocusedComponent()

    override fun disposeUIResources() {
        panel?.let { Disposer.dispose(it) }
        panel = null
    }
}
