package com.tanner.bip.yms

import com.intellij.compiler.options.CompileStepBeforeRun
import com.intellij.compiler.options.MakeProjectStepBeforeRun
import com.intellij.execution.BeforeRunTask
import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.RunManagerEx
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.ShortenCommandLine
import com.intellij.execution.application.ApplicationConfiguration
import com.intellij.execution.application.ApplicationConfigurationType
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.roots.OrderRootType
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.encoding.EncodingProjectManager
import com.tanner.base.BusinessException
import com.tanner.base.YonDevToolsPaths
import com.tanner.bip.client.BipNetworkUtil
import com.tanner.bip.config.BipCredentialStore
import com.tanner.bip.config.BipProjectSdkHelper
import com.tanner.bip.config.BipProjectSettings
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isRegularFile

object YmsRunConfigGenerator {

    const val YMS_MAIN_CLASS: String = "iuap.yms.YMSLauncher"
    const val LAUNCHER_MODULE_NAME: String = "yonbip-yms-bootstrap"
    const val DEFAULT_RUN_CONFIG_NAME: String = "YonBIP YMS Middleware"

    private val JDK_21_MODULE_FLAGS = listOf(
        "--add-exports java.base/sun.security.action=ALL-UNNAMED",
        "--add-exports java.naming/com.sun.jndi.ldap=ALL-UNNAMED",
        "--add-exports java.naming/com.sun.jndi.url.ldap=ALL-UNNAMED",
        "--add-exports jdk.naming.dns/com.sun.jndi.dns=ALL-UNNAMED",
        "--add-exports jdk.naming.dns/com.sun.jndi.url.dns=ALL-UNNAMED",
        "--add-exports java.security.jgss/sun.security.krb5.internal=ALL-UNNAMED",
        "--add-exports jdk.attach/sun.tools.attach=ALL-UNNAMED",
        "--add-exports jdk.management.agent/jdk.internal.agent=ALL-UNNAMED",
        "--add-exports java.base/jdk.internal.vm=ALL-UNNAMED",
        "--add-opens java.base/java.util=ALL-UNNAMED",
        "--add-opens java.base/java.lang=ALL-UNNAMED",
        "--add-opens java.base/java.util.concurrent=ALL-UNNAMED",
        "--add-opens java.base/java.io=ALL-UNNAMED",
        "--add-opens java.base/java.nio=ALL-UNNAMED",
        "--add-opens java.base/sun.nio.ch=ALL-UNNAMED",
        "--add-opens java.naming/javax.naming.spi=ALL-UNNAMED",
        "--add-opens java.naming/com.sun.naming.internal=ALL-UNNAMED",
        "--add-opens jdk.naming.rmi/com.sun.jndi.url.rmi=ALL-UNNAMED",
        "--add-opens java.naming/javax.naming=ALL-UNNAMED",
        "--add-opens java.rmi/java.rmi=ALL-UNNAMED",
        "--add-opens java.sql/java.sql=ALL-UNNAMED",
        "--add-opens java.management/javax.management=ALL-UNNAMED",
        "--add-opens java.base/java.lang.reflect=ALL-UNNAMED",
        "--add-opens java.desktop/java.awt.image=ALL-UNNAMED",
        "--add-opens java.base/java.security=ALL-UNNAMED",
        "--add-opens java.base/java.net=ALL-UNNAMED",
        "--add-opens java.base/java.text=ALL-UNNAMED",
        "--add-opens java.base/sun.net.www.protocol.https=ALL-UNNAMED"
    )

    data class LaunchParameters(
        val ymsHome: Path,
        val libProjectsFile: Path,
        val bindIpv4: String,
        val serverPort: Int,
        val envCode: String,
        val accessKey: String,
        val accessSecret: String,
        val ymsVersion: String,
        val selectedModules: List<String>,
        val encryptedRdbga: String,
        val jdkFeatureVersion: Int = 21
    )

    @JvmStatic
    fun buildVmParameters(params: LaunchParameters): String {
        val home = params.ymsHome.toAbsolutePath().toString()
        val lines = mutableListOf<String>()
        lines.add("-Dfile.encoding=UTF-8")
        lines.add("-Dsun.stdout.encoding=UTF-8")
        lines.add("-Dsun.stderr.encoding=UTF-8")
        if (params.jdkFeatureVersion >= 19) {
            lines.add("-Dstdout.encoding=UTF-8")
            lines.add("-Dstderr.encoding=UTF-8")
        }
        lines.add(quoteProp("javax.net.ssl.trustStore", "$home/cacerts"))
        lines.add("-Dapp.metainfo.ping_connect_timeout=200")
        lines.add(quoteProp("YMS_WORK_PATH", "$home/workarea"))
        lines.add("-DYMS-DEV=true")
        lines.add("-DYMS-DEV-MODE=debug")
        lines.add(quoteProp("yms.log.path", "$home/logs"))
        lines.add(quoteProp("yms.dev.libProjectsFile", params.libProjectsFile.toAbsolutePath().toString()))
        lines.add("-Dapp.metainfo.preferred-networks=${params.bindIpv4}")
        lines.add("-Dserver.port=${params.serverPort}")
        lines.add("-Dyms_fetch_config_version=2.0.0")
        lines.add("-Dinotify_enable=false")
        lines.add("-Dapp.metainfo.start_mode=static")
        lines.add("-Dyms.bootstrap.enableNewConfig=true")
        if (requiresLegacyLocalConfFlag(params.ymsVersion)) {
            lines.add("-Duse_local_conf=true")
        }
        if (params.encryptedRdbga.isNotBlank()) {
            lines.add("-Drdbga=${params.encryptedRdbga}")
        }
        if (params.jdkFeatureVersion >= 17) {
            lines.addAll(JDK_21_MODULE_FLAGS)
        }
        return lines.joinToString("\n")
    }

    @JvmStatic
    fun buildEnvironmentVariables(params: LaunchParameters): Map<String, String> {
        val joinedModules = params.selectedModules.joinToString(",")
        return linkedMapOf(
            "mw_profiles_active" to params.envCode.ifBlank { "dev" },
            "YDS_STATE" to "debugging",
            "access.key" to params.accessKey,
            "enable_cloud_debug" to "true",
            "YMS_ENABLE_MODULE" to joinedModules,
            "yms_enable_module" to joinedModules
        )
    }

    @JvmStatic
    fun requiresLegacyLocalConfFlag(ymsVersion: String?): Boolean {
        val v = ymsVersion?.trim().orEmpty()
        if (!v.startsWith("8.2.")) return false
        val patchPart = v.substringBefore("-").split(".").getOrNull(2)?.toIntOrNull() ?: return false
        return patchPart < 100
    }

    @JvmStatic
    fun resolveShortenCommandLine(jdkFeatureVersion: Int): ShortenCommandLine {
        return if (jdkFeatureVersion >= 9) {
            ShortenCommandLine.ARGS_FILE
        } else {
            ShortenCommandLine.CLASSPATH_FILE
        }
    }

    /**
     * Replaces the default single-module `Make` step (`CompileStepBeforeRun` on the empty `yonbip-yms-bootstrap`
     * launcher module) with `Build Project` (`MakeProjectStepBeforeRun`), so editing Java code in any workspace
     * Maven module and clicking IDEA's Run/Debug button incrementally compiles updated `.class` files into each
     * module's `target/classes/` before `YMSLauncher` boots—without polluting `YMSLauncher`'s isolated classpath.
     */
    @JvmStatic
    fun configureMakeProjectBeforeRunTasks(
        existingTasks: List<BeforeRunTask<*>>
    ): List<BeforeRunTask<*>> {
        val makeProjectTask = MakeProjectStepBeforeRun.MakeProjectBeforeRunTask().apply {
            isEnabled = true
        }
        val preserved = existingTasks.filter { task ->
            task.providerId != CompileStepBeforeRun.ID &&
                task.providerId != MakeProjectStepBeforeRun.ID
        }
        return listOf(makeProjectTask) + preserved
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun createOrUpdateRunConfiguration(
        project: Project,
        ymsHome: Path,
        activeModules: List<YmsHomeDeployService.DeployedYmsModule>
    ): RunnerAndConfigurationSettings {
        val ymsJar = ymsHome.resolve(YmsHomeDeployService.YMS_BOOTSTRAP_JAR)
        if (!ymsJar.isRegularFile()) {
            throw BusinessException("未找到 $ymsJar，请先执行 YMS Home 部署")
        }

        val bipSettings = BipProjectSettings.getInstance(project)
        val state = bipSettings.state
        val expectedOrigin = bipSettings.effectiveYmsCloudOrigin(project)
        val configDir = ymsHome.resolve("config")
        if (expectedOrigin.isNotBlank() && Files.isDirectory(configDir)) {
            YmsConfigSyncService.verifyConfigBundleScope(
                configDir = configDir,
                expectedOrigin = expectedOrigin,
                expectedEnvCode = state.envCode.ifBlank { "dev" },
                requireConsoleConfigs = false
            )
        }
        val bindIp = BipNetworkUtil.resolveLocalBindIpv4(state.serverBindAddress, state.serverBindAddressPattern)
        val port = state.serverPort

        val rdbgaItems = activeModules.map { RdbgaCodec.RdbgaItem(it.name, it.context, bindIp, port) }
        val encryptedRdbga = RdbgaCodec.mergeAndEncodeBase64(rdbgaItems, state.externalRdbgaEntries)
        val libListFile = ymsHome.resolve(YmsHomeDeployService.LIBRARY_PROJECTS_LIST_FILE)
        if (!libListFile.isRegularFile()) {
            Files.writeString(libListFile, "")
        }

        val traceLogDir = ymsHome.resolve("logs")
        Files.createDirectories(traceLogDir)

        val jdkFeature = BipProjectSdkHelper.getProjectSdkFeature(project) ?: 21
        val launchParams = LaunchParameters(
            ymsHome = ymsHome,
            libProjectsFile = libListFile,
            bindIpv4 = bindIp,
            serverPort = port,
            envCode = state.envCode.ifBlank { "dev" },
            accessKey = state.accessKey.trim(),
            accessSecret = BipCredentialStore.getAccessSecret(project).trim(),
            ymsVersion = state.ymsVersion.trim(),
            selectedModules = activeModules.map { it.name },
            encryptedRdbga = encryptedRdbga,
            jdkFeatureVersion = jdkFeature
        )

        ensureUtf8ProjectEncoding(project)
        val launcherModule = ensureLauncherBootstrapModule(project, ymsHome, ymsJar)
        val runManager = RunManager.getInstance(project)
        val existing = runManager.findConfigurationByName(DEFAULT_RUN_CONFIG_NAME)
        if (existing != null && existing.configuration !is ApplicationConfiguration) {
            throw BusinessException("已存在同名但非 Java Application 类型的运行配置: $DEFAULT_RUN_CONFIG_NAME")
        }

        val runnerSettings = existing
            ?: runManager.createConfiguration(DEFAULT_RUN_CONFIG_NAME, ApplicationConfigurationType::class.java)
        val appConf = runnerSettings.configuration as ApplicationConfiguration
        appConf.mainClassName = YMS_MAIN_CLASS
        appConf.setModule(launcherModule)
        // Always inherit the project's Project SDK as the single source of truth
        appConf.isAlternativeJrePathEnabled = false
        appConf.alternativeJrePath = null
        appConf.workingDirectory = ymsHome.toAbsolutePath().toString()
        appConf.vmParameters = buildVmParameters(launchParams)
        appConf.envs = buildEnvironmentVariables(launchParams)
        appConf.isPassParentEnvs = true
        appConf.shortenCommandLine = resolveShortenCommandLine(jdkFeature)

        if (existing == null) {
            runManager.addConfiguration(runnerSettings)
        }
        val runManagerEx = RunManagerEx.getInstanceEx(project)
        val updatedBeforeRun = configureMakeProjectBeforeRunTasks(runManagerEx.getBeforeRunTasks(appConf))
        runManagerEx.setBeforeRunTasks(appConf, updatedBeforeRun)
        runManager.selectedConfiguration = runnerSettings
        ApplicationManager.getApplication().executeOnPooledThread {
            ChromeCdpLauncher.syncIfAliveAndEnsureWatchdog(project)
        }
        return runnerSettings
    }

    @JvmStatic
    fun executeRunConfiguration(settings: RunnerAndConfigurationSettings, debugMode: Boolean) {
        val executor = if (debugMode) {
            DefaultDebugExecutor.getDebugExecutorInstance()
        } else {
            DefaultRunExecutor.getRunExecutorInstance()
        }
        ApplicationManager.getApplication().invokeLater {
            ProgramRunnerUtil.executeConfiguration(settings, executor)
        }
    }

    private fun ensureLauncherBootstrapModule(project: Project, ymsHome: Path, ymsJar: Path): Module {
        var resolvedModule: Module? = null
        val workspaceRoot = YonDevToolsPaths.projectRoot(project) ?: ymsHome
        val targetImlPath = YonDevToolsPaths.ensureProjectYmsBootstrapImlPath(workspaceRoot, LAUNCHER_MODULE_NAME)
            .toAbsolutePath()
            .normalize()
        val legacyImlPath = ymsHome.resolve(".idea-$LAUNCHER_MODULE_NAME.iml").toAbsolutePath().normalize()
        val task = Runnable {
            WriteCommandAction.runWriteCommandAction(project) {
                VirtualFileManager.getInstance().syncRefresh()
                val moduleManager = ModuleManager.getInstance(project)
                var mod = moduleManager.findModuleByName(LAUNCHER_MODULE_NAME)
                if (mod != null && (legacyImlPath.isRegularFile() || !targetImlPath.isRegularFile())) {
                    val modifiable = moduleManager.getModifiableModel()
                    modifiable.disposeModule(mod)
                    modifiable.commit()
                    mod = null
                }
                if (mod == null) {
                    val modifiable = moduleManager.getModifiableModel()
                    mod = modifiable.newModule(targetImlPath.toString(), "JAVA_MODULE")
                    modifiable.commit()
                }
                runCatching { Files.deleteIfExists(legacyImlPath) }
                val rootModel = ModuleRootManager.getInstance(mod).modifiableModel
                rootModel.inheritSdk()
                rootModel.orderEntries
                    .filterIsInstance<com.intellij.openapi.roots.LibraryOrderEntry>()
                    .forEach { rootModel.removeOrderEntry(it) }

                val libTable = rootModel.moduleLibraryTable.modifiableModel
                val lib = libTable.createLibrary("yms-bootstrap-jar")
                val libMod = lib.modifiableModel
                libMod.addRoot(VfsUtil.getUrlForLibraryRoot(ymsJar.toFile()), OrderRootType.CLASSES)
                libMod.commit()
                libTable.commit()
                rootModel.commit()
                resolvedModule = mod
            }
        }
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) {
            task.run()
        } else {
            app.invokeAndWait(task)
        }
        return resolvedModule ?: throw BusinessException("创建 YMS 启动引导模块失败")
    }

    private fun ensureUtf8ProjectEncoding(project: Project) {
        val task = Runnable {
            runCatching {
                val encMgr = EncodingProjectManager.getInstance(project)
                if (!encMgr.defaultCharsetName.equals("UTF-8", ignoreCase = true)) {
                    encMgr.defaultCharsetName = "UTF-8"
                }
            }
        }
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) {
            task.run()
        } else {
            app.invokeAndWait(task)
        }
    }

    private fun quoteProp(key: String, value: String): String {
        val escaped = value.replace("\"", "\\\"")
        return if (escaped.contains(" ")) "-D$key=\"$escaped\"" else "-D$key=$escaped"
    }
}
