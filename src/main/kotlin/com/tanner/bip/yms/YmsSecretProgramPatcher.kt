package com.tanner.bip.yms

import com.intellij.execution.Executor
import com.intellij.execution.application.ApplicationConfiguration
import com.intellij.execution.configurations.JavaParameters
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.runners.JavaProgramPatcher
import com.tanner.bip.config.BipCredentialStore
import com.tanner.bip.config.BipProjectSettings

/**
 * Injects `access.key` and `access.secret` from [BipCredentialStore] (IDEA PasswordSafe) strictly
 * in-memory at JVM launch time so secrets are never persisted in `.idea/workspace.xml` or `.run/` XML files.
 */
class YmsSecretProgramPatcher : JavaProgramPatcher() {

    override fun patchJavaParameters(
        executor: Executor,
        configuration: RunProfile,
        javaParameters: JavaParameters
    ) {
        val appConfig = configuration as? ApplicationConfiguration ?: return
        if (appConfig.mainClassName != YmsRunConfigGenerator.YMS_MAIN_CLASS) {
            return
        }
        val project = appConfig.project
        if (project.isDisposed) {
            return
        }
        val bipSettings = BipProjectSettings.getInstance(project)
        bipSettings.hydrateFromVsCodeIfMissing(project)
        val ak = bipSettings.state.accessKey.trim()
        val sk = BipCredentialStore.getAccessSecret(project).trim()
        if (ak.isNotEmpty()) {
            javaParameters.addEnv("access.key", ak)
        }
        if (sk.isNotEmpty()) {
            javaParameters.addEnv("access.secret", sk)
        }
    }
}
