package com.tanner.module

import com.intellij.ide.util.projectWizard.ModuleWizardStep
import com.intellij.openapi.options.ConfigurationException
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.COLUMNS_LARGE
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import javax.swing.JComponent

class UapModuleWizardStep(private val builder: UapModuleBuilder) : ModuleWizardStep() {

    private val namePattern = Regex("[\\p{L}\\p{N}._-]+")
    private val ncModuleCodeField = JBTextField().apply {
        emptyText.text = "留空则默认使用模块名称"
    }
    private val bindClasspathCheck = JBCheckBox("创建后自动绑定当前项目的 UAP 类路径", true)

    private val stepPanel = panel {
        group("UAP 模块配置") {
            row("NC 模块编码：") {
                cell(ncModuleCodeField)
                    .columns(COLUMNS_LARGE)
                    .align(AlignX.FILL)
                    .comment("用于生成 META-INF/module.xml 中的 name 属性")
            }
            row {
                cell(bindClasspathCheck)
            }
        }
    }

    override fun getComponent(): JComponent = stepPanel

    override fun validate(): Boolean {
        val code = ncModuleCodeField.text.trim()
        if (code.isNotEmpty() && (!namePattern.matches(code) || code == "." || code == "..")) {
            throw ConfigurationException("NC 模块编码仅支持字母、数字、点、下划线或短横线")
        }
        return true
    }

    override fun updateDataModel() {
        builder.markWizardConfigured(ncModuleCodeField.text.trim(), bindClasspathCheck.isSelected)
    }
}
