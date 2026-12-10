package com.tanner.devconfig

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.MessageType
import com.intellij.openapi.util.Disposer
import com.tanner.base.BusinessException
import com.tanner.devconfig.ui.DataSourceViewHost
import com.tanner.ui.UapNotifications
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextField

/**
 * Thin DialogWrapper host delegating UI and state entirely to [UapDevConfigPanel].
 */
class DevConfigDialog private constructor(
    project: Project?,
    private val configPanel: UapDevConfigPanel
) : DialogWrapper(project), DataSourceViewHost by configPanel.dataSourceComponent {

    constructor(project: Project?) : this(project, UapDevConfigPanel(project, embeddedInSettings = false))

    private var applyDialogAction: Action? = null

    init {
        configPanel.dataSourceComponent.addLoadingStateListener { loading ->
            isOKActionEnabled = !loading
            applyDialogAction?.isEnabled = !loading
        }
        title = "UAP 集成配置"
        isResizable = true
        init()
    }

    override fun doOKAction() {
        try {
            configPanel.saveAll()
            super.doOKAction()
        } catch (e: BusinessException) {
            UapNotifications.error(projectContext, "保存 UAP 配置失败", e.message ?: "请检查配置")
        }
    }

    override fun createActions(): Array<Action> {
        okAction.putValue(Action.NAME, "确定")
        cancelAction.putValue(Action.NAME, "取消")
        val applyAction = object : AbstractAction("应用") {
            override fun actionPerformed(event: ActionEvent) {
                try {
                    configPanel.saveCurrentTab()
                    UapNotifications.showInlineBalloon(
                        configPanel.component,
                        "当前标签页配置已保存",
                        MessageType.INFO
                    )
                } catch (e: BusinessException) {
                    UapNotifications.error(projectContext, "应用配置失败", e.message ?: "请检查配置")
                }
            }
        }
        applyDialogAction = applyAction
        return arrayOf(okAction, applyAction, cancelAction)
    }

    override fun getDimensionServiceKey(): String = "yon.devtools.uap.config.dialog"

    override fun getPreferredFocusedComponent(): JComponent = configPanel.preferredFocusedComponent()

    override fun createCenterPanel(): JComponent = configPanel.component

    override fun dispose() {
        Disposer.dispose(configPanel)
        super.dispose()
    }

    val tabIndex: Int
        get() = configPanel.tabs().selectedIndex

    var isLibFlag: Boolean
        get() = configPanel.isLibSynced
        set(value) {
            configPanel.isLibSynced = value
        }

    val isModulesInitialized: Boolean
        get() = configPanel.isModulesInitialized

    fun homeField(): JTextField = configPanel.homeField()
    fun requiredModulesTable(): JTable = configPanel.requiredModulesTable()
    fun selectedModulesTable(): JTable = configPanel.selectedModulesTable()
    fun tabs(): JTabbedPane = configPanel.tabs()
}
