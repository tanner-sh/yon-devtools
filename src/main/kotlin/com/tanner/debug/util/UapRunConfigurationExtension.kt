package com.tanner.debug.util

import com.intellij.execution.ExecutionException
import com.intellij.execution.RunConfigurationExtension
import com.intellij.execution.application.ApplicationConfiguration
import com.intellij.execution.configurations.JavaParameters
import com.intellij.execution.configurations.RunConfigurationBase
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.configurations.RuntimeConfigurationWarning
import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.execution.ParametersListUtil
import com.tanner.base.BusinessException
import com.tanner.base.UapHomeProfileDetector
import com.tanner.base.UapProjectEnvironment
import com.tanner.library.action.LibrariesUtil
import java.nio.file.Files
import java.nio.file.Path

/**
 * Intercepts local UAP Run / Debug launches to:
 * 1. Enforce pre-launch consistency across Project NC Home, IDEA UAP Libraries, and Run Configuration.
 * 2. Transparently inject the Java 8 zero-mutation runtime (`uap-debug-runtime.jar`) for Tomcat 8.5/9
 *    server runs without modifying any file inside NC Home or mutating the saved Run Configuration.
 */
class UapRunConfigurationExtension : RunConfigurationExtension() {

    override fun isApplicableFor(configuration: RunConfigurationBase<*>): Boolean {
        val appConfig = configuration as? ApplicationConfiguration ?: return false
        return CreatApplicationConfigurationUtil.isManagedUapMainClass(appConfig.mainClassName)
    }

    override fun validateConfiguration(configuration: RunConfigurationBase<*>, isExecution: Boolean) {
        val appConfig = configuration as? ApplicationConfiguration ?: return
        if (!CreatApplicationConfigurationUtil.isManagedUapMainClass(appConfig.mainClassName)) return
        val error = validateConsistency(appConfig) ?: return
        if (isExecution) {
            throw RuntimeConfigurationError(error)
        } else {
            throw RuntimeConfigurationWarning(error)
        }
    }

    override fun <T : RunConfigurationBase<*>> updateJavaParameters(
        configuration: T,
        params: JavaParameters,
        runnerSettings: RunnerSettings?
    ) {
        val appConfig = configuration as? ApplicationConfiguration ?: return
        if (!CreatApplicationConfigurationUtil.isManagedUapMainClass(appConfig.mainClassName)) return

        val consistencyError = validateConsistency(appConfig)
        if (consistencyError != null) {
            throw ExecutionException(consistencyError)
        }

        if (appConfig.mainClassName != CreatApplicationConfigurationUtil.SERVER_CLASS) {
            return
        }

        val env = UapProjectEnvironment.getInstance(appConfig.project) ?: return
        if (!env.zeroMutationMode) {
            return
        }

        val homePath = env.uapHomePath.trim()
        if (homePath.isEmpty()) {
            return
        }
        val profile = UapHomeProfileDetector.detect(homePath) ?: return
        if (!profile.supportsZeroMutationHook) {
            LOG.info("Skipping zero-mutation Tomcat hook for container=${profile.containerKind} at $homePath")
            return
        }
        val delegateApp = profile.resolveActiveWebAppName(env.activeWebApp)
        if (delegateApp.isEmpty()) {
            LOG.info("No active hotwebs app resolved for zero-mutation hook at $homePath; launching directly.")
            return
        }

        val runtimeJar = try {
            UapDebugRuntimeLocator.resolveRuntimeJar()
        } catch (e: BusinessException) {
            throw ExecutionException(e.message ?: "无法加载 UAP 零侵入调试运行时", e)
        }

        applyZeroMutationLaunchParameters(
            params = params,
            runtimeJar = runtimeJar,
            homeDir = profile.homeDir,
            delegateApp = delegateApp,
            targetMainClass = CreatApplicationConfigurationUtil.SERVER_CLASS
        )
    }

    private fun validateConsistency(appConfig: ApplicationConfiguration): String? {
        val project = appConfig.project
        val env = UapProjectEnvironment.getInstance(project) ?: return null
        val libraryRoots = LibrariesUtil.collectProjectUapLibraryRootPaths(project)
        return checkLaunchConsistency(
            configuredHome = env.uapHomePath,
            activeWebApp = env.activeWebApp,
            zeroMutationMode = env.zeroMutationMode,
            workingDirectory = appConfig.workingDirectory,
            vmParameters = appConfig.vmParameters,
            mainClassName = appConfig.mainClassName,
            libraryRootPaths = libraryRoots
        )
    }

    companion object {
        private val LOG = Logger.getInstance(UapRunConfigurationExtension::class.java)

        @JvmStatic
        fun applyZeroMutationLaunchParameters(
            params: JavaParameters,
            runtimeJar: Path,
            homeDir: Path,
            delegateApp: String,
            targetMainClass: String = CreatApplicationConfigurationUtil.SERVER_CLASS
        ) {
            params.classPath.addFirst(runtimeJar.toAbsolutePath().normalize().toString())
            params.vmParametersList.addProperty(UapDebugRuntimeLocator.PROP_DELEGATE_APPS, delegateApp)
            params.vmParametersList.addProperty(
                UapDebugRuntimeLocator.PROP_HOME,
                homeDir.toAbsolutePath().normalize().toString()
            )
            params.vmParametersList.addProperty(UapDebugRuntimeLocator.PROP_TARGET_MAIN, targetMainClass)
            params.mainClass = UapDebugRuntimeLocator.BOOTSTRAP_MAIN_CLASS
        }

        /**
         * Pure consistency verifier comparing project NC Home, run configuration working directory /
         * `-Dnc.server.location`, active WebApp existence, and IDEA project UAP library roots.
         * Returns `null` when consistent, or a clear Chinese diagnostic message on mismatch.
         */
        @JvmStatic
        fun checkLaunchConsistency(
            configuredHome: String?,
            activeWebApp: String?,
            zeroMutationMode: Boolean,
            workingDirectory: String?,
            vmParameters: String?,
            mainClassName: String?,
            libraryRootPaths: List<Path>
        ): String? {
            val trimmedHome = configuredHome?.trim().orEmpty()
            if (trimmedHome.isEmpty()) {
                return "当前项目尚未配置 NC Home，请先在「Tools -> Yon DevTools -> UAP / NCC」中配置后再启动"
            }
            val homeDir = normalizeExistingOrAbsolute(Path.of(trimmedHome))
            if (!Files.isDirectory(homeDir)) {
                return "当前项目配置的 NC Home 目录不存在：$homeDir"
            }

            val profile = UapHomeProfileDetector.detect(homeDir)
            val expectedRoot = normalizeExistingOrAbsolute(profile.effectiveAppRoot)

            val trimmedWorkDir = workingDirectory?.trim().orEmpty()
            if (trimmedWorkDir.isNotEmpty()) {
                val workPath = normalizeExistingOrAbsolute(Path.of(trimmedWorkDir))
                if (workPath != homeDir && workPath != expectedRoot) {
                    return "运行配置工作目录与当前项目 NC Home 不一致（运行配置：$workPath，当前项目：$expectedRoot），请重新保存配置或重新生成运行配置"
                }
            }

            val serverLocation = extractVmProperty(vmParameters, "nc.server.location")
            if (!serverLocation.isNullOrBlank()) {
                val serverLocPath = normalizeExistingOrAbsolute(Path.of(serverLocation.trim()))
                if (serverLocPath != homeDir && serverLocPath != expectedRoot) {
                    return "运行配置参数 -Dnc.server.location 与当前项目 NC Home 不一致（参数值：$serverLocPath，当前项目：$expectedRoot），请重新保存配置"
                }
            }

            if (libraryRootPaths.isNotEmpty()) {
                val mismatchedRoot = libraryRootPaths.firstOrNull { root ->
                    val normRoot = normalizeExistingOrAbsolute(root)
                    !normRoot.startsWith(homeDir) && !normRoot.startsWith(expectedRoot)
                }
                if (mismatchedRoot != null) {
                    return "项目 UAP 依赖库与当前配置的 NC Home 不一致（检测到外部依赖路径：$mismatchedRoot），请先执行「同步类路径」后再启动调试"
                }
            }

            if (zeroMutationMode &&
                mainClassName == CreatApplicationConfigurationUtil.SERVER_CLASS &&
                !profile.isSpringBootLayout()
            ) {
                val explicitApp = activeWebApp?.trim().orEmpty()
                if (explicitApp.isNotEmpty() && profile.webApps.none { it.name == explicitApp }) {
                    return "当前选择的调试 Web 应用「$explicitApp」在 NC Home 的 hotwebs 目录中不存在，请在 UAP 配置中重新选择"
                }
            }

            return null
        }

        @JvmStatic
        fun extractVmProperty(vmParameters: String?, propertyName: String): String? {
            if (vmParameters.isNullOrBlank()) return null
            val prefix = "-D$propertyName="
            val tokens = ParametersListUtil.parse(vmParameters)
            for (token in tokens) {
                if (token.startsWith(prefix)) {
                    return token.substring(prefix.length)
                }
            }
            return null
        }

        private fun normalizeExistingOrAbsolute(path: Path): Path {
            val abs = path.toAbsolutePath().normalize()
            return try {
                if (Files.exists(abs)) {
                    abs.toRealPath()
                } else {
                    var ancestor: Path? = abs.parent
                    val trailing = ArrayDeque<Path>()
                    abs.fileName?.let { trailing.addFirst(it) }
                    while (ancestor != null && !Files.exists(ancestor)) {
                        ancestor.fileName?.let { trailing.addFirst(it) }
                        ancestor = ancestor.parent
                    }
                    if (ancestor != null) {
                        var resolved = ancestor.toRealPath()
                        for (segment in trailing) {
                            resolved = resolved.resolve(segment)
                        }
                        resolved.normalize()
                    } else {
                        abs
                    }
                }
            } catch (_: Exception) {
                abs
            }
        }
    }
}
