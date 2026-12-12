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
 * 1. Enforce strict pre-launch consistency across Project NC Home, IDEA UAP Libraries,
 *    actual module runtime classpath, `-Duap.hotwebs`, and original `ResourceInitor` target directory.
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
        val error = validateConsistency(appConfig, runtimeClassPathEntries = emptyList()) ?: return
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

        val runtimeCpPaths = params.classPath.pathList.mapNotNull { raw ->
            if (raw.isNullOrBlank()) null else runCatching { Path.of(raw) }.getOrNull()
        }
        val vmTokens = params.vmParametersList.list
        val effectiveVmParams = if (vmTokens.isNotEmpty()) {
            ParametersListUtil.join(vmTokens)
        } else {
            appConfig.vmParameters
        }
        val consistencyError = validateConsistency(
            appConfig,
            runtimeClassPathEntries = runtimeCpPaths,
            effectiveVmParameters = effectiveVmParams
        )
        if (consistencyError != null) {
            throw ExecutionException(consistencyError)
        }

        if (appConfig.mainClassName != CreatApplicationConfigurationUtil.SERVER_CLASS) {
            return
        }

        val env = UapProjectEnvironment.getInstance(appConfig.project) ?: return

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

        val jarConflicts = profile.detectJarConflicts(delegateApp)
        if (jarConflicts.hasConflicts()) {
            LOG.warn(
                "Zero-mutation launch detected ${jarConflicts.differingJarCount}/${jarConflicts.sameNameJarCount} " +
                    "same-name differing JARs between hotwebs/$delegateApp/WEB-INF/lib and external/lib " +
                    "(samples=${jarConflicts.sampleNames}). Effective precedence: " +
                    "Project Output > hotwebs/$delegateApp/WEB-INF/classes > external/classes > " +
                    "hotwebs/$delegateApp/WEB-INF/lib > external/lib."
            )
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

    private fun validateConsistency(
        appConfig: ApplicationConfiguration,
        runtimeClassPathEntries: List<Path>,
        effectiveVmParameters: String? = appConfig.vmParameters
    ): String? {
        val project = appConfig.project
        val env = UapProjectEnvironment.getInstance(project) ?: return null
        val libraryRoots = LibrariesUtil.collectProjectUapLibraryRootPaths(project)
        return checkLaunchConsistency(
            configuredHome = env.uapHomePath,
            activeWebApp = env.activeWebApp,
            zeroMutationMode = true,
            workingDirectory = appConfig.workingDirectory,
            vmParameters = effectiveVmParameters,
            mainClassName = appConfig.mainClassName,
            libraryRootPaths = libraryRoots,
            lastSyncedHomePath = env.lastSyncedHomePath,
            lastSyncedWebApp = env.lastSyncedWebApp,
            lastSyncedZeroMutationMode = env.lastSyncedZeroMutationMode,
            runtimeClassPathEntries = runtimeClassPathEntries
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
            return checkLaunchConsistency(
                configuredHome = configuredHome,
                activeWebApp = activeWebApp,
                zeroMutationMode = zeroMutationMode,
                workingDirectory = workingDirectory,
                vmParameters = vmParameters,
                mainClassName = mainClassName,
                libraryRootPaths = libraryRootPaths,
                lastSyncedHomePath = null,
                lastSyncedWebApp = null,
                lastSyncedZeroMutationMode = null,
                runtimeClassPathEntries = emptyList()
            )
        }

        /**
         * Pure consistency verifier comparing:
         * - Project NC Home vs RunConfig working directory & `-Dnc.server.location`
         * - IDEA project UAP library roots (non-empty, within current Home, matching active WebApp, no stale app)
         * - Last successful library sync snapshot (catches "sync later" stale state after switching apps/Home/mode)
         * - Actual runtime `JavaParameters.classPath` (missing roots, stale sibling app roots, precedence order)
         * - `-Duap.hotwebs` inclusion of target debug app
         * - Original `ResourceInitor` hardcoded scan directory compatibility (R2)
         * - Target webapp `WEB-INF/web.xml` presence (R5)
         */
        @JvmStatic
        fun checkLaunchConsistency(
            configuredHome: String?,
            activeWebApp: String?,
            zeroMutationMode: Boolean,
            workingDirectory: String?,
            vmParameters: String?,
            mainClassName: String?,
            libraryRootPaths: List<Path>,
            lastSyncedHomePath: String?,
            lastSyncedWebApp: String?,
            lastSyncedZeroMutationMode: String?,
            runtimeClassPathEntries: List<Path>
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

            val serverLocationValues = extractVmPropertyValues(vmParameters, "nc.server.location")
                .map { it.trim() }
            if (serverLocationValues.size > 1) {
                val distinctLocations = serverLocationValues.map { raw ->
                    if (raw.isEmpty()) "" else normalizeExistingOrAbsolute(Path.of(raw)).toString()
                }.distinct()
                if (distinctLocations.size > 1) {
                    val rendered = serverLocationValues.joinToString(", ") { it.ifEmpty { "<空>" } }
                    return "运行配置包含冲突的重复参数 -Dnc.server.location（$rendered），请只保留一个有效值"
                }
            }
            if (serverLocationValues.isNotEmpty()) {
                val serverLocation = serverLocationValues.last()
                if (serverLocation.isEmpty()) {
                    return "运行配置参数 -Dnc.server.location 最终生效值为空，请移除空的覆盖参数"
                }
                val serverLocPath = normalizeExistingOrAbsolute(Path.of(serverLocation))
                if (serverLocPath != homeDir && serverLocPath != expectedRoot) {
                    return "运行配置参数 -Dnc.server.location 与当前项目 NC Home 不一致（参数值：$serverLocPath，当前项目：$expectedRoot），请重新保存配置"
                }
            }

            val normalizedLibraryRoots = libraryRootPaths.map { normalizeExistingOrAbsolute(it) }
            if (normalizedLibraryRoots.isEmpty()) {
                return "项目尚未同步 UAP 依赖库，请先执行「同步类路径」后再启动调试"
            }

            val mismatchedRoot = normalizedLibraryRoots.firstOrNull { normRoot ->
                !normRoot.startsWith(homeDir) && !normRoot.startsWith(expectedRoot)
            }
            if (mismatchedRoot != null) {
                return "项目 UAP 依赖库与当前配置的 NC Home 不一致（检测到外部依赖路径：$mismatchedRoot），请先执行「同步类路径」后再启动调试"
            }

            // Verify recorded sync snapshot if present (catches switching Home/App/mode with "sync later")
            val syncedHomeRaw = lastSyncedHomePath?.trim().orEmpty()
            if (syncedHomeRaw.isNotEmpty()) {
                val syncedHome = normalizeExistingOrAbsolute(Path.of(syncedHomeRaw))
                if (syncedHome != homeDir) {
                    return "项目 UAP 依赖库上次同步于其他 Home（$syncedHome），与当前 NC Home（$homeDir）不一致，请先重新执行「同步类路径」"
                }
            }
            val syncedModeRaw = lastSyncedZeroMutationMode?.trim().orEmpty()
            if (syncedModeRaw.isNotEmpty() && syncedModeRaw.toBoolean() != zeroMutationMode) {
                return "类加载模式已切换，但项目依赖库尚未按当前模式重新同步，请先执行「同步类路径」后再启动"
            }

            if (!zeroMutationMode ||
                mainClassName != CreatApplicationConfigurationUtil.SERVER_CLASS ||
                profile.isSpringBootLayout()
            ) {
                return null
            }

            val explicitApp = activeWebApp?.trim().orEmpty()
            if (explicitApp.isNotEmpty() && profile.webApps.none { it.name == explicitApp }) {
                return "当前选择的调试 Web 应用「$explicitApp」在 NC Home 的 hotwebs 目录中不存在，请在 UAP 配置中重新选择"
            }

            val activeAppInfo = profile.resolveActiveWebApp(activeWebApp) ?: return null
            val activeAppName = activeAppInfo.name

            val syncedAppRaw = lastSyncedWebApp?.trim().orEmpty()
            if (syncedAppRaw.isNotEmpty() && syncedAppRaw != activeAppName) {
                return "调试 Web 应用已从「$syncedAppRaw」切换为「$activeAppName」，但项目类路径尚未重新同步，请先执行「同步类路径」后再启动"
            }

            // R5: Ensure the selected webapp actually has WEB-INF/web.xml deployable by Tomcat
            if (!activeAppInfo.hasWebXml) {
                return "调试应用「$activeAppName」缺少 hotwebs/$activeAppName/WEB-INF/web.xml，Tomcat 无法部署该 Web 应用，请检查 Home 目录完整性"
            }

            // R2: Verify original ResourceInitor hardcoded scan directory matches the selected debug app
            if (profile.supportsZeroMutationHook) {
                val initorInfo = profile.detectResourceInitorTarget(activeAppName)
                if (initorInfo != null && initorInfo.targetAppName != activeAppName) {
                    return "原厂业务配置加载器 ResourceInitor（${initorInfo.sourceLocation}）硬编码扫描 " +
                        "hotwebs/${initorInfo.targetAppName}/WEB-INF，与当前选择的调试应用「$activeAppName」不一致。" +
                        "继续启动会导致 Java 类加载自「$activeAppName」而 Action/鉴权 XML 错读自「${initorInfo.targetAppName}」。" +
                        "请改选「${initorInfo.targetAppName}」，或在 Home 中提供匹配的 ResourceInitor 补丁类。"
                }
            }

            // R1: Verify -Duap.hotwebs has no conflicting duplicates (including blank overrides) and includes the active debug app
            val hotwebsValues = extractVmPropertyValues(vmParameters, "uap.hotwebs")
                .map { it.trim() }
            if (hotwebsValues.size > 1) {
                val distinctHotwebs = hotwebsValues
                    .map { raw -> raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet() }
                    .distinct()
                if (distinctHotwebs.size > 1) {
                    val rendered = hotwebsValues.joinToString(", ") { it.ifEmpty { "<空>" } }
                    return "运行配置包含冲突的重复参数 -Duap.hotwebs（$rendered），请只保留一个有效值"
                }
            }
            if (hotwebsValues.isNotEmpty()) {
                val rawHotwebs = hotwebsValues.last()
                val hotwebsSet = rawHotwebs.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                if (hotwebsSet.isEmpty()) {
                    return "运行配置参数 -Duap.hotwebs 最终生效值为空，未包含当前目标调试应用「$activeAppName」，请重新保存配置或刷新运行配置"
                }
                if (activeAppName !in hotwebsSet) {
                    return "运行配置参数 -Duap.hotwebs=$rawHotwebs 未包含当前目标调试应用「$activeAppName」，请重新保存配置或刷新运行配置"
                }
            }

            val hotwebsRoot = normalizeExistingOrAbsolute(homeDir.resolve("hotwebs"))
            val expectedAppClasses = normalizeExistingOrAbsolute(activeAppInfo.webInfDir.resolve("classes"))
            val expectedAppLib = normalizeExistingOrAbsolute(activeAppInfo.webInfDir.resolve("lib"))
            val expectedExtClasses = normalizeExistingOrAbsolute(homeDir.resolve("external").resolve("classes"))
            val expectedExtLib = normalizeExistingOrAbsolute(homeDir.resolve("external").resolve("lib"))

            // R1: Block stale sibling hotwebs app roots in project libraries
            findStaleHotwebApp(normalizedLibraryRoots, hotwebsRoot, activeAppName)?.let { staleApp ->
                return "项目依赖库中仍残留旧调试应用「$staleApp」的目录（当前目标应用：$activeAppName），请先重新执行「同步类路径」后再启动"
            }

            // R1: Verify required non-empty roots of the selected active app are present in project libraries
            if (activeAppInfo.classesFileCount > 0 && !containsRootOrChild(normalizedLibraryRoots, expectedAppClasses)) {
                return "项目依赖库缺少目标应用「$activeAppName」的 WEB-INF/classes 目录，请先重新执行「同步类路径」后再启动"
            }
            if (activeAppInfo.libJarCount > 0 && !containsRootOrChild(normalizedLibraryRoots, expectedAppLib)) {
                return "项目依赖库缺少目标应用「$activeAppName」的 WEB-INF/lib 目录，请先重新执行「同步类路径」后再启动"
            }

            // R1: Also validate actual launch-time JavaParameters.classPath when available
            if (runtimeClassPathEntries.isNotEmpty()) {
                val normalizedRuntimeCp = runtimeClassPathEntries.map { normalizeExistingOrAbsolute(it) }
                findStaleHotwebApp(normalizedRuntimeCp, hotwebsRoot, activeAppName)?.let { staleApp ->
                    return "实际启动类路径中仍残留旧调试应用「$staleApp」的依赖（当前目标应用：$activeAppName），请先重新执行「同步类路径」后再启动"
                }
                if (activeAppInfo.classesFileCount > 0 && !containsRootOrChild(normalizedRuntimeCp, expectedAppClasses)) {
                    return "实际启动类路径缺少目标应用「$activeAppName」的 WEB-INF/classes，请先重新执行「同步类路径」后再启动"
                }
                if (activeAppInfo.libJarCount > 0 && !containsRootOrChild(normalizedRuntimeCp, expectedAppLib)) {
                    return "实际启动类路径缺少目标应用「$activeAppName」的 WEB-INF/lib JAR，请先重新执行「同步类路径」后再启动"
                }
                val orderError = verifyClasspathPrecedence(
                    normalizedRuntimeCp = normalizedRuntimeCp,
                    activeAppName = activeAppName,
                    expectedAppClasses = expectedAppClasses,
                    expectedExtClasses = expectedExtClasses,
                    expectedAppLib = expectedAppLib,
                    expectedExtLib = expectedExtLib
                )
                if (orderError != null) {
                    return orderError
                }
            }

            return null
        }

        private fun findStaleHotwebApp(
            entries: List<Path>,
            hotwebsRoot: Path,
            activeAppName: String
        ): String? {
            for (entry in entries) {
                if (!entry.startsWith(hotwebsRoot) || entry == hotwebsRoot) continue
                val rel = hotwebsRoot.relativize(entry)
                if (rel.nameCount >= 2 && rel.getName(1).toString() == "WEB-INF") {
                    val appName = rel.getName(0).toString()
                    if (appName != activeAppName) {
                        return appName
                    }
                }
            }
            return null
        }

        private fun containsRootOrChild(entries: List<Path>, expectedDir: Path): Boolean {
            return entries.any { it == expectedDir || it.startsWith(expectedDir) }
        }

        private fun firstIndexOfRootOrChild(entries: List<Path>, expectedDir: Path): Int {
            return entries.indexOfFirst { it == expectedDir || it.startsWith(expectedDir) }
        }

        private fun verifyClasspathPrecedence(
            normalizedRuntimeCp: List<Path>,
            activeAppName: String,
            expectedAppClasses: Path,
            expectedExtClasses: Path,
            expectedAppLib: Path,
            expectedExtLib: Path
        ): String? {
            val appClassesIdx = firstIndexOfRootOrChild(normalizedRuntimeCp, expectedAppClasses)
            val extClassesIdx = firstIndexOfRootOrChild(normalizedRuntimeCp, expectedExtClasses)
            val appLibIdx = firstIndexOfRootOrChild(normalizedRuntimeCp, expectedAppLib)
            val extLibIdx = firstIndexOfRootOrChild(normalizedRuntimeCp, expectedExtLib)

            if (appClassesIdx >= 0 && extClassesIdx >= 0 && appClassesIdx > extClassesIdx) {
                return "实际启动类路径顺序异常：hotwebs/$activeAppName/WEB-INF/classes 排在 external/classes 之后，请重新执行「同步类路径」"
            }
            if (appClassesIdx >= 0 && appLibIdx >= 0 && appClassesIdx > appLibIdx) {
                return "实际启动类路径顺序异常：hotwebs/$activeAppName/WEB-INF/classes 排在 WEB-INF/lib 之后，请重新执行「同步类路径」"
            }
            if (appClassesIdx >= 0 && extLibIdx >= 0 && appClassesIdx > extLibIdx) {
                return "实际启动类路径顺序异常：hotwebs/$activeAppName/WEB-INF/classes 排在 external/lib 之后，请重新执行「同步类路径」"
            }
            if (extClassesIdx >= 0 && appLibIdx >= 0 && extClassesIdx > appLibIdx) {
                return "实际启动类路径顺序异常：external/classes 排在 hotwebs/$activeAppName/WEB-INF/lib 之后，请重新执行「同步类路径」"
            }
            if (extClassesIdx >= 0 && extLibIdx >= 0 && extClassesIdx > extLibIdx) {
                return "实际启动类路径顺序异常：external/classes 排在 external/lib 之后，请重新执行「同步类路径」"
            }
            if (appLibIdx >= 0 && extLibIdx >= 0 && appLibIdx > extLibIdx) {
                return "实际启动类路径顺序异常：hotwebs/$activeAppName/WEB-INF/lib 排在 external/lib 之后，请重新执行「同步类路径」"
            }
            return null
        }

        @JvmStatic
        fun extractVmPropertyValues(vmParameters: String?, propertyName: String): List<String> {
            if (vmParameters.isNullOrBlank()) return emptyList()
            val bareToken = "-D$propertyName"
            val prefix = "$bareToken="
            val tokens = ParametersListUtil.parse(vmParameters)
            val values = ArrayList<String>(2)
            for (token in tokens) {
                when {
                    token == bareToken -> values.add("")
                    token.startsWith(prefix) -> values.add(token.substring(prefix.length))
                }
            }
            return values
        }

        /**
         * Returns the effective JVM system property value (last occurrence wins, matching HotSpot JVM semantics).
         */
        @JvmStatic
        fun extractVmProperty(vmParameters: String?, propertyName: String): String? {
            return extractVmPropertyValues(vmParameters, propertyName).lastOrNull()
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
