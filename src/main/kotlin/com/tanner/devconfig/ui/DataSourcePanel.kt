package com.tanner.devconfig.ui

import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.RowLayout
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.tanner.abs.AbstractDataSourceDialog
import java.awt.FlowLayout
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JPanel

/**
 * Shared IntelliJ Kotlin UI DSL v2 datasource editor used across configuration and export views.
 */
class DataSourcePanel(dialog: AbstractDataSourceDialog, showRoles: Boolean) {

    val dbBox: ComboBox<String> = ComboBox()
    val dbTypeBox: ComboBox<String> = ComboBox()
    val driverBox: ComboBox<String> = ComboBox()
    val hostText: JBTextField = JBTextField()
    val portText: JBTextField = JBTextField()
    val dbNameText: JBTextField = JBTextField()
    val oidText: JBTextField = JBTextField()
    val userText: JBTextField = JBTextField()
    val pwdText: JBPasswordField = JBPasswordField()
    val baseChx: JBCheckBox = JBCheckBox("基准库").apply { isEnabled = false }
    val devChx: JBCheckBox = JBCheckBox("开发库 (design)").apply { isEnabled = false }

    val dataSourceActions: JPanel = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
        isOpaque = false
    }
    val roleActions: JPanel = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
        isOpaque = false
    }

    val panel: JPanel

    init {
        hostText.emptyText.text = "例如 127.0.0.1"
        portText.emptyText.text = "端口"
        dbNameText.emptyText.text = "数据库 / 实例名"
        oidText.emptyText.text = "两位字母，如 XX"
        userText.emptyText.text = "数据库用户名"

        panel = panel {
            row("数据源：") {
                cell(dbBox).align(AlignX.FILL).resizableColumn()
                cell(dataSourceActions)
            }
            row("数据库类型：") {
                cell(dbTypeBox).align(AlignX.FILL).resizableColumn()
                label("驱动类型：")
                cell(driverBox).align(AlignX.FILL).resizableColumn()
            }.layout(RowLayout.PARENT_GRID)
            row("主机地址：") {
                cell(hostText).align(AlignX.FILL).resizableColumn()
                label("端口：")
                cell(portText).align(AlignX.FILL).resizableColumn()
            }.layout(RowLayout.PARENT_GRID)
            row("数据库名：") {
                cell(dbNameText).align(AlignX.FILL).resizableColumn()
                label("OID 标识：")
                cell(oidText).align(AlignX.FILL).resizableColumn()
            }.layout(RowLayout.PARENT_GRID)
            row("用户名：") {
                cell(userText).align(AlignX.FILL).resizableColumn()
                label("密码：")
                cell(pwdText).align(AlignX.FILL).resizableColumn()
            }.layout(RowLayout.PARENT_GRID)

            if (showRoles) {
                row("数据源角色：") {
                    cell(devChx)
                    cell(baseChx)
                    cell(roleActions).align(AlignX.RIGHT).resizableColumn()
                }
            }
        }

        register(dialog)
    }

    private fun register(dialog: AbstractDataSourceDialog) {
        dialog.addComponent("dbBox", dbBox)
        dialog.addComponent("dbTypeBox", dbTypeBox)
        dialog.addComponent("driverBox", driverBox)
        dialog.addComponent("hostText", hostText)
        dialog.addComponent("portText", portText)
        dialog.addComponent("dbNameText", dbNameText)
        dialog.addComponent("oidText", oidText)
        dialog.addComponent("userText", userText)
        dialog.addComponent("pwdText", pwdText)
        dialog.addComponent("baseChx", baseChx)
        dialog.addComponent("devChx", devChx)
        dialog.addComponent("dsTab", panel)
    }
}
