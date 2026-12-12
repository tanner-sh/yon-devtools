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
    const val BOUND_SCOPE_ENV_KEY: String = "YON_DEVTOOLS_YMS_SCOPE"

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

    data class LaunchParameters @JvmOverloads constructor(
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
        val jdkFeatureVersion: Int = 21,
        val ymsCloudOrigin: String = ""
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
        val activeEnv = params.envCode.ifBlank { "dev" }
        val envs = linkedMapOf(
            "mw_profiles_active" to activeEnv,
            "YDS_STATE" to "debugging",
            "access.key" to params.accessKey,
            "enable_cloud_debug" to "true",
            "YMS_ENABLE_MODULE" to joinedModules,
            "yms_enable_module" to joinedModules
        )
        if (params.ymsCloudOrigin.isNotBlank()) {
            envs[BOUND_SCOPE_ENV_KEY] = YmsConfigSyncService.computeIpNodeMappingScope(params.ymsCloudOrigin, activeEnv)
        }
        return envs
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
            jdkFeatureVersion = jdkFeature,
            ymsCloudOrigin = expectedOrigin
        )

        val runManager = RunManager.getInstance(project)
        val (existingManagedSettings, resolvedConfigName) = resolveManagedRunConfigurationTarget(runManager)
        val launcherModule = ensureLauncherBootstrapModule(project, ymsHome, ymsJar)
        ensureUtf8ProjectEncoding(project)

        val runnerSettings = existingManagedSettings
            ?: runManager.createConfiguration(resolvedConfigName, ApplicationConfigurationType::class.java)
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

        if (existingManagedSettings == null) {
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
    fun isPluginGeneratedYmsApplicationConfig(appConfig: ApplicationConfiguration): Boolean {
        if (appConfig.mainClassName != YMS_MAIN_CLASS) return false
        val envs = appConfig.envs
        val modName = appConfig.configurationModule.moduleName.orEmpty()
        return envs.containsKey(BOUND_SCOPE_ENV_KEY) ||
            envs.containsKey("YDS_STATE") ||
            modName == LAUNCHER_MODULE_NAME ||
            modName.startsWith("$LAUNCHER_MODULE_NAME-managed")
    }

    /**
     * Resolves an existing plugin-owned YMS Run Configuration or allocates a non-conflicting managed name
     * so user-owned configurations sharing [DEFAULT_RUN_CONFIG_NAME] are never overwritten.
     */
    @JvmStatic
    fun resolveManagedRunConfigurationTarget(runManager: RunManager): Pair<RunnerAndConfigurationSettings?, String> {
        val defaultExisting = runManager.findConfigurationByName(DEFAULT_RUN_CONFIG_NAME)
        if (defaultExisting == null) {
            return null to DEFAULT_RUN_CONFIG_NAME
        }
        val defaultApp = defaultExisting.configuration as? ApplicationConfiguration
        if (defaultApp != null && isPluginGeneratedYmsApplicationConfig(defaultApp)) {
            return defaultExisting to DEFAULT_RUN_CONFIG_NAME
        }
        // User owns DEFAULT_RUN_CONFIG_NAME -> preserve it untouched and use a dedicated managed name
        var suffix = 1
        while (true) {
            val candidateName = if (suffix == 1) {
                "$DEFAULT_RUN_CONFIG_NAME (Managed)"
            } else {
                "$DEFAULT_RUN_CONFIG_NAME (Managed $suffix)"
            }
            val existing = runManager.findConfigurationByName(candidateName)
            if (existing == null) {
                return null to candidateName
            }
            val app = existing.configuration as? ApplicationConfiguration
            if (app != null && isPluginGeneratedYmsApplicationConfig(app)) {
                return existing to candidateName
            }
            suffix++
        }
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun verifySavedApplicationConfiguration(appConfig: ApplicationConfiguration) {
        if (!isPluginGeneratedYmsApplicationConfig(appConfig)) return
        val project = appConfig.project
        if (project.isDisposed) return
        val bipSettings = BipProjectSettings.getInstance(project)
        bipSettings.hydrateFromVsCodeIfMissing(project)
        val currentOrigin = bipSettings.effectiveYmsCloudOrigin(project)
        val currentEnvCode = bipSettings.state.envCode.ifBlank { "dev" }
        val workDirStr = appConfig.workingDirectory?.trim().orEmpty()
        val ymsHomeDir = if (workDirStr.isNotEmpty()) {
            val expanded = runCatching {
                com.intellij.execution.util.ProgramParametersUtil.expandPathAndMacros(
                    workDirStr,
                    appConfig.configurationModule.module,
                    project
                )
            }.getOrDefault(workDirStr).let { raw ->
                val basePath = project.basePath.orEmpty()
                if (basePath.isNotEmpty()) raw.replace("\$PROJECT_DIR\$", basePath) else raw
            }
            runCatching { java.nio.file.Paths.get(expanded).normalize() }.getOrNull()
        } else {
            runCatching { bipSettings.effectiveYmsHome(project) }.getOrNull()
        }
        verifyPreLaunchEnvironment(
            ymsHomeDir = ymsHomeDir,
            envs = appConfig.envs,
            currentOrigin = currentOrigin,
            currentEnvCode = currentEnvCode
        )
    }

    /**
     * Verifies on EVERY launch (including toolbar Run/Debug of a previously saved Run Configuration) that:
     * 1. The Run Configuration's bound `(origin|envCode)` scope matches the current project settings; and
     * 2. `<ymsHomeDir>/config`'s on-disk route & console middleware config bundle matches that same scope.
     */
    @JvmStatic
    @Throws(BusinessException::class)
    fun verifyPreLaunchEnvironment(
        ymsHomeDir: Path?,
        envs: Map<String, String>,
        currentOrigin: String?,
        currentEnvCode: String?
    ) {
        val effectiveProjectEnv = currentEnvCode?.trim().orEmpty().ifEmpty { "dev" }
        val currentProjectScope = if (!currentOrigin.isNullOrBlank()) {
            YmsConfigSyncService.computeIpNodeMappingScope(currentOrigin, effectiveProjectEnv)
        } else {
            ""
        }

        val boundScope = envs[BOUND_SCOPE_ENV_KEY]?.trim().orEmpty()
        val profileEnv = envs["mw_profiles_active"]?.trim().orEmpty()
        if (boundScope.isNotEmpty() && currentProjectScope.isNotEmpty() && boundScope != currentProjectScope) {
            throw BusinessException(
                "已保存的 YMS 运行配置绑定环境 ($boundScope) 与当前项目环境 ($currentProjectScope) 不一致，请先在「YMS 本地启动与联调中心」重新同步并更新运行配置"
            )
        }
        if (profileEnv.isEmpty()) {
            throw BusinessException(
                "已保存的 YMS 运行配置缺少 mw_profiles_active 环境变量，请先在「YMS 本地启动与联调中心」重新生成运行配置"
            )
        }
        if (profileEnv != effectiveProjectEnv) {
            throw BusinessException(
                "已保存的 YMS 运行配置环境 (mw_profiles_active=$profileEnv) 与当前项目环境 ($effectiveProjectEnv) 不一致，请重新同步并更新运行配置"
            )
        }

        if (ymsHomeDir == null || !Files.isDirectory(ymsHomeDir)) {
            throw BusinessException("YMS Home 工作目录不存在: ${ymsHomeDir ?: "(未配置)"}")
        }

        val targetScope = boundScope.ifEmpty { currentProjectScope }
        if (targetScope.isEmpty()) {
            throw BusinessException("当前项目未配置 YonBIP 工作台或 YMSCloud 地址，无法核验 YMS 启动配置作用域")
        }
        val sepIdx = targetScope.indexOf('|')
        val scopeOrigin = if (sepIdx > 0) targetScope.substring(0, sepIdx) else currentOrigin.orEmpty()
        val scopeEnv = if (sepIdx > 0 && sepIdx + 1 < targetScope.length) {
            targetScope.substring(sepIdx + 1)
        } else {
            effectiveProjectEnv
        }
        if (profileEnv != scopeEnv) {
            throw BusinessException(
                "已保存的 YMS 运行配置实际变量 (mw_profiles_active=$profileEnv) 与绑定作用域 ($targetScope) 冲突，请重新同步并更新运行配置"
            )
        }

        val configDir = ymsHomeDir.resolve("config")
        val mappingFile = configDir.resolve(YmsConfigSyncService.IP_NODE_MAPPING_FILE)
        if (!Files.isDirectory(configDir) || !mappingFile.isRegularFile()) {
            throw BusinessException("YMS 配置目录缺少路由文件 ($mappingFile)，请先同步 YMS 配置")
        }
        YmsConfigSyncService.validateIpNodeMappingFile(mappingFile)
        val enabledModules = envs["YMS_ENABLE_MODULE"]?.trim().orEmpty()
            .ifEmpty { envs["yms_enable_module"]?.trim().orEmpty() }
        YmsConfigSyncService.verifyConfigBundleScope(
            configDir = configDir,
            expectedOrigin = scopeOrigin,
            expectedEnvCode = scopeEnv,
            requireConsoleConfigs = enabledModules.isNotEmpty()
        )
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

    internal fun isPluginOwnedLauncherModule(mod: Module): Boolean {
        val rootManager = ModuleRootManager.getInstance(mod)
        val hasBootstrapLib = rootManager.orderEntries
            .filterIsInstance<com.intellij.openapi.roots.LibraryOrderEntry>()
            .any { it.libraryName == "yms-bootstrap-jar" }
        return hasBootstrapLib && rootManager.contentRoots.isEmpty()
    }

    private fun ensureLauncherBootstrapModule(project: Project, ymsHome: Path, ymsJar: Path): Module {
        var resolvedModule: Module? = null
        val workspaceRoot = YonDevToolsPaths.projectRoot(project) ?: ymsHome
        val task = Runnable {
            WriteCommandAction.runWriteCommandAction(project) {
                VirtualFileManager.getInstance().syncRefresh()
                val moduleManager = ModuleManager.getInstance(project)

                var chosenName = LAUNCHER_MODULE_NAME
                var targetImlPath = YonDevToolsPaths.ensureProjectYmsBootstrapImlPath(workspaceRoot, chosenName)
                    .toAbsolutePath()
                    .normalize()
                var legacyImlPath = ymsHome.resolve(".idea-$chosenName.iml").toAbsolutePath().normalize()
                var mod = moduleManager.findModuleByName(chosenName)

                if (mod != null && !isPluginOwnedLauncherModule(mod)) {
                    // Existing module belongs to the user -> preserve it untouched and allocate a dedicated managed module name
                    var suffix = 1
                    while (true) {
                        chosenName = if (suffix == 1) {
                            "$LAUNCHER_MODULE_NAME-managed"
                        } else {
                            "$LAUNCHER_MODULE_NAME-managed-$suffix"
                        }
                        targetImlPath = YonDevToolsPaths.ensureProjectYmsBootstrapImlPath(workspaceRoot, chosenName)
                            .toAbsolutePath()
                            .normalize()
                        legacyImlPath = ymsHome.resolve(".idea-$chosenName.iml").toAbsolutePath().normalize()
                        val candidate = moduleManager.findModuleByName(chosenName)
                        if (candidate == null || isPluginOwnedLauncherModule(candidate)) {
                            mod = candidate
                            break
                        }
                        suffix++
                    }
                }

                if (mod != null && (legacyImlPath.isRegularFile() || !targetImlPath.isRegularFile())) {
                    val modifiable = moduleManager.getModifiableModel()
                    modifiable.disposeModule(mod!!)
                    modifiable.commit()
                    mod = null
                }
                if (mod == null) {
                    val modifiable = moduleManager.getModifiableModel()
                    mod = modifiable.newModule(targetImlPath.toString(), "JAVA_MODULE")
                    modifiable.commit()
                }
                runCatching { Files.deleteIfExists(legacyImlPath) }
                val finalMod = mod!!
                val rootModel = ModuleRootManager.getInstance(finalMod).modifiableModel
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
                resolvedModule = finalMod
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
