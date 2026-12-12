package com.tanner.bip.yms

import com.intellij.execution.ExecutionException
import com.intellij.execution.RunConfigurationExtension
import com.intellij.execution.application.ApplicationConfiguration
import com.intellij.execution.configurations.JavaParameters
import com.intellij.execution.configurations.RunConfigurationBase
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.configurations.RuntimeConfigurationWarning
import com.tanner.base.BusinessException

/**
 * Enforces environment scope consistency on every launch of a plugin-generated `YonBIP YMS Middleware`
 * [ApplicationConfiguration] (including direct toolbar Run / Debug clicks on previously saved configurations).
 */
class YmsRunConfigurationExtension : RunConfigurationExtension() {

    override fun isApplicableFor(configuration: RunConfigurationBase<*>): Boolean {
        val appConfig = configuration as? ApplicationConfiguration ?: return false
        return YmsRunConfigGenerator.isPluginGeneratedYmsApplicationConfig(appConfig)
    }

    override fun validateConfiguration(configuration: RunConfigurationBase<*>, isExecution: Boolean) {
        val appConfig = configuration as? ApplicationConfiguration ?: return
        if (!YmsRunConfigGenerator.isPluginGeneratedYmsApplicationConfig(appConfig)) return
        try {
            YmsRunConfigGenerator.verifySavedApplicationConfiguration(appConfig)
        } catch (e: BusinessException) {
            val msg = e.message ?: "YMS 运行配置环境作用域校验未通过"
            if (isExecution) {
                throw RuntimeConfigurationError(msg)
            } else {
                throw RuntimeConfigurationWarning(msg)
            }
        }
    }

    override fun <T : RunConfigurationBase<*>> updateJavaParameters(
        configuration: T,
        params: JavaParameters,
        runnerSettings: RunnerSettings?
    ) {
        val appConfig = configuration as? ApplicationConfiguration ?: return
        if (!YmsRunConfigGenerator.isPluginGeneratedYmsApplicationConfig(appConfig)) return
        try {
            YmsRunConfigGenerator.verifySavedApplicationConfiguration(appConfig)
        } catch (e: BusinessException) {
            throw ExecutionException(e.message ?: "YMS 运行配置环境作用域校验未通过", e)
        }
    }
}
