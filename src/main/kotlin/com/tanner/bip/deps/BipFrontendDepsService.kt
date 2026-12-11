package com.tanner.bip.deps

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.util.EnvironmentUtil
import com.tanner.base.BusinessException
import com.tanner.bip.client.BipHttpClient
import com.tanner.bip.config.BipProjectSettings
import com.tanner.ui.UapNotifications
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

object BipFrontendDepsService {

    const val NPMRC_FILE_NAME: String = ".npmrc"
    private const val YONYOU_NPM_PROBE_PACKAGE: String = "ynpm-tool"
    private const val PROBE_CACHE_TTL_MS: Long = 5 * 60 * 1000L

    enum class RegistrySourceReason {
        EXPLICIT_CONFIG,
        PUBLIC_CLOUD_DEFAULT,
        PUBLIC_YONYOU_REACHABLE,
        PRIVATE_INTRANET_FALLBACK
    }

    data class ResolvedNpmRegistryPlan(
        val primaryRegistry: String,
        val fallbackRegistry: String? = null,
        val sourceReason: RegistrySourceReason
    )

    @Volatile
    private var cachedShellProbedNodeBin: Path? = null

    @Volatile
    private var shellProbeAttempted: Boolean = false

    @Volatile
    private var cachedPublicNpmProbe: Pair<Long, Boolean>? = null

    @JvmStatic
    @JvmOverloads
    fun resolveNpmRegistryPlan(
        project: Project,
        publicRegistryReachabilityProbe: (String) -> Boolean = ::isYonyouPublicNpmReachable
    ): ResolvedNpmRegistryPlan {
        val settings = BipProjectSettings.getInstance(project)
        val explicit = settings.state.npmRegistryUrl.trim()
        val wbOrigin = settings.effectiveWorkbenchOrigin(project)
        return computeNpmRegistryPlan(explicit, wbOrigin, publicRegistryReachabilityProbe)
    }

    @JvmStatic
    fun computeNpmRegistryPlan(
        explicitRegistry: String?,
        workbenchOrigin: String?,
        publicRegistryReachabilityProbe: (String) -> Boolean
    ): ResolvedNpmRegistryPlan {
        val cleanExplicit = explicitRegistry?.trim().orEmpty()
        if (cleanExplicit.isNotEmpty()) {
            return ResolvedNpmRegistryPlan(
                primaryRegistry = cleanExplicit,
                fallbackRegistry = null,
                sourceReason = RegistrySourceReason.EXPLICIT_CONFIG
            )
        }
        val cleanWb = com.tanner.bip.client.BipEndpointResolver.normalizeOrigin(workbenchOrigin.orEmpty())
        val publicDefault = BipProjectSettings.DEFAULT_NPM_REGISTRY_URL
        if (cleanWb.isEmpty() || BipProjectSettings.isPublicCloudOrigin(cleanWb)) {
            return ResolvedNpmRegistryPlan(
                primaryRegistry = publicDefault,
                fallbackRegistry = null,
                sourceReason = RegistrySourceReason.PUBLIC_CLOUD_DEFAULT
            )
        }
        val privateRegistry = "$cleanWb/artifactory/api/npm/ynpm-all/"
        return if (publicRegistryReachabilityProbe(publicDefault)) {
            ResolvedNpmRegistryPlan(
                primaryRegistry = publicDefault,
                fallbackRegistry = privateRegistry,
                sourceReason = RegistrySourceReason.PUBLIC_YONYOU_REACHABLE
            )
        } else {
            ResolvedNpmRegistryPlan(
                primaryRegistry = privateRegistry,
                fallbackRegistry = null,
                sourceReason = RegistrySourceReason.PRIVATE_INTRANET_FALLBACK
            )
        }
    }

    @JvmStatic
    fun isYonyouPublicNpmReachable(registryUrl: String = BipProjectSettings.DEFAULT_NPM_REGISTRY_URL): Boolean {
        val now = System.currentTimeMillis()
        val cached = cachedPublicNpmProbe
        if (cached != null && now - cached.first < PROBE_CACHE_TTL_MS) {
            return cached.second
        }
        val probeUrl = registryUrl.trim().trimEnd('/') + "/$YONYOU_NPM_PROBE_PACKAGE"
        val reachable = try {
            val client = HttpClient.newBuilder()
                .sslContext(BipHttpClient.resolvePlatformSslContext())
                .connectTimeout(Duration.ofMillis(2200))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build()
            val headReq = HttpRequest.newBuilder(URI.create(probeUrl))
                .timeout(Duration.ofMillis(2500))
                .method("HEAD", HttpRequest.BodyPublishers.noBody())
                .build()
            val resp = client.send(headReq, HttpResponse.BodyHandlers.discarding())
            resp.statusCode() in 200..399
        } catch (_: Exception) {
            false
        }
        cachedPublicNpmProbe = now to reachable
        return reachable
    }

    @JvmStatic
    fun upsertProjectNpmrc(feDir: Path, registryUrl: String): Path {
        val normalizedRegistry = registryUrl.trim().ifEmpty { BipProjectSettings.DEFAULT_NPM_REGISTRY_URL }
        val npmrcPath = feDir.resolve(NPMRC_FILE_NAME)
        val existing = if (npmrcPath.isRegularFile()) {
            Files.readString(npmrcPath, StandardCharsets.UTF_8)
        } else {
            ""
        }
        val updated = mergeRegistryLine(existing, normalizedRegistry)
        Files.createDirectories(feDir)
        Files.writeString(npmrcPath, updated, StandardCharsets.UTF_8)
        runCatching {
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(npmrcPath)?.refresh(false, false)
        }
        return npmrcPath
    }

    @JvmStatic
    fun mergeRegistryLine(existingContent: String, registryUrl: String): String {
        val targetLine = "registry=${registryUrl.trim()}"
        if (existingContent.isBlank()) {
            return "$targetLine\n"
        }
        var replaced = false
        val lines = existingContent.lines().map { line ->
            val trimmed = line.trim()
            if (!trimmed.startsWith("#") && !trimmed.startsWith(";") &&
                trimmed.startsWith("registry", ignoreCase = true) &&
                trimmed.substringAfter("registry", "").trimStart().startsWith("=")
            ) {
                replaced = true
                targetLine
            } else {
                line
            }
        }.toMutableList()

        if (!replaced) {
            if (lines.lastOrNull()?.isEmpty() == true) {
                lines.add(lines.size - 1, targetLine)
            } else {
                lines.add(targetLine)
            }
        }
        return lines.joinToString("\n").trimEnd() + "\n"
    }

    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun buildNpmInstallCommandLine(
        feProject: BipFrontendProjectScanner.FeProjectInfo,
        project: Project? = null,
        registryUrl: String? = null,
        skipSslVerifyOverride: Boolean? = null,
        extraCaCertsOverride: String? = null
    ): GeneralCommandLine {
        val state = project?.let { BipProjectSettings.getInstance(it).state }
        val configuredDir = state?.nodeBinDirectoryPath
        val skipSsl = skipSslVerifyOverride ?: (state?.npmSkipSslVerify == true)
        val extraCa = resolveEffectiveNodeExtraCaCerts(extraCaCertsOverride ?: state?.nodeExtraCaCertsPath)
        val npmExe = resolveNpmExecutable(configuredDir)
        val cleanRegistry = registryUrl?.trim().orEmpty()
        val args = buildList {
            add("install")
            if (cleanRegistry.isNotEmpty()) {
                add("--registry=$cleanRegistry")
            }
            if (!extraCa.isNullOrEmpty()) {
                add("--cafile=$extraCa")
            }
            if (skipSsl) {
                add("--strict-ssl=false")
            }
            add("--legacy-peer-deps")
        }
        return createIsolatedNodeCommandLine(
            executable = npmExe,
            workingDir = feProject.directory,
            args = args,
            configuredNodeDir = configuredDir,
            registryUrl = cleanRegistry,
            skipSslVerify = skipSsl,
            extraCaCertsPath = extraCa
        )
    }

    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun buildNpmScriptCommandLine(
        feDirectory: Path,
        scriptName: String,
        extraArgs: List<String> = emptyList(),
        project: Project? = null,
        registryUrl: String? = null,
        skipSslVerifyOverride: Boolean? = null,
        extraCaCertsOverride: String? = null
    ): GeneralCommandLine {
        val state = project?.let { BipProjectSettings.getInstance(it).state }
        val configuredDir = state?.nodeBinDirectoryPath
        val skipSsl = skipSslVerifyOverride ?: (state?.npmSkipSslVerify == true)
        val extraCa = resolveEffectiveNodeExtraCaCerts(extraCaCertsOverride ?: state?.nodeExtraCaCertsPath)
        val npmExe = resolveNpmExecutable(configuredDir)
        val args = buildList {
            add("run")
            add(scriptName)
            if (extraArgs.isNotEmpty()) {
                add("--")
                addAll(extraArgs)
            }
        }
        return createIsolatedNodeCommandLine(
            executable = npmExe,
            workingDir = feDirectory,
            args = args,
            configuredNodeDir = configuredDir,
            registryUrl = registryUrl?.trim(),
            skipSslVerify = skipSsl,
            extraCaCertsPath = extraCa
        )
    }

    @JvmStatic
    fun resolveEffectiveNodeExtraCaCerts(configuredCaPath: String? = null): String? {
        val explicit = configuredCaPath?.trim().orEmpty()
        if (explicit.isNotEmpty()) {
            return explicit
        }
        val fromEnvUtil = EnvironmentUtil.getValue("NODE_EXTRA_CA_CERTS")?.trim().orEmpty()
        if (fromEnvUtil.isNotEmpty()) {
            return fromEnvUtil
        }
        val fromSysEnv = System.getenv("NODE_EXTRA_CA_CERTS")?.trim().orEmpty()
        return fromSysEnv.takeIf { it.isNotEmpty() }
    }

    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun resolveNpmExecutable(configuredNodeDir: String? = null): Path =
        resolveNodeToolExecutable(if (SystemInfo.isWindows) "npm.cmd" else "npm", configuredNodeDir)

    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun resolveNodeExecutable(configuredNodeDir: String? = null): Path =
        resolveNodeToolExecutable(if (SystemInfo.isWindows) "node.exe" else "node", configuredNodeDir)

    @JvmName("createIsolatedNodeCommandLine")
    @JvmOverloads
    internal fun createIsolatedNodeCommandLine(
        executable: Path,
        workingDir: Path,
        args: List<String>,
        configuredNodeDir: String? = null,
        registryUrl: String? = null,
        skipSslVerify: Boolean = false,
        extraCaCertsPath: String? = null
    ): GeneralCommandLine {
        val pathSegments = LinkedHashSet<String>()
        // Ensure BOTH npm's bin directory and node's bin directory are at the front of PATH
        executable.parent?.toAbsolutePath()?.toString()?.takeIf { it.isNotEmpty() }?.let(pathSegments::add)
        runCatching { resolveNodeExecutable(configuredNodeDir) }.getOrNull()
            ?.parent?.toAbsolutePath()?.toString()?.takeIf { it.isNotEmpty() }?.let(pathSegments::add)

        EnvironmentUtil.getValue("PATH")?.split(File.pathSeparator)
            ?.filter { it.isNotBlank() }?.forEach(pathSegments::add)
        System.getenv("PATH")?.split(File.pathSeparator)
            ?.filter { it.isNotBlank() }?.forEach(pathSegments::add)
        if (!SystemInfo.isWindows) {
            pathSegments.addAll(listOf("/opt/homebrew/bin", "/usr/local/bin", "/usr/bin", "/bin"))
        }

        val mergedPath = pathSegments.joinToString(File.pathSeparator)
        val cmd = GeneralCommandLine(executable.toAbsolutePath().toString())
            .withWorkDirectory(workingDir.toFile())
            .withParameters(args)
            .withEnvironment("PATH", mergedPath)
        val effectiveCa = resolveEffectiveNodeExtraCaCerts(extraCaCertsPath)
        if (!effectiveCa.isNullOrEmpty()) {
            cmd.withEnvironment("NODE_EXTRA_CA_CERTS", effectiveCa)
            cmd.withEnvironment("npm_config_cafile", effectiveCa)
        }
        if (skipSslVerify) {
            cmd.withEnvironment("NODE_TLS_REJECT_UNAUTHORIZED", "0")
            cmd.withEnvironment("npm_config_strict_ssl", "false")
        }
        val cleanRegistry = registryUrl?.trim().orEmpty()
        if (cleanRegistry.isNotEmpty()) {
            cmd.withEnvironment("npm_config_registry", cleanRegistry)
        }
        return cmd
    }

    @JvmStatic
    fun collectCandidateNodeBinDirs(
        userHome: String,
        envPath: String? = null,
        configuredNodeDir: String? = null
    ): List<Path> {
        val candidateDirs = mutableListOf<Path>()

        // 0. Project-configured custom Node.js directory (accepts <root>, <root>/bin, or path to node binary)
        val custom = configuredNodeDir?.trim().orEmpty()
        if (custom.isNotEmpty()) {
            val customPath = Paths.get(custom)
            when {
                customPath.isRegularFile() -> customPath.parent?.let(candidateDirs::add)
                customPath.resolve("bin").isDirectory() -> {
                    candidateDirs.add(customPath.resolve("bin"))
                    candidateDirs.add(customPath)
                }
                else -> candidateDirs.add(customPath)
            }
        }

        // 1. Environment PATH (IDEA login shell environment + process environment)
        envPath?.split(File.pathSeparator)
            ?.filter { it.isNotBlank() }
            ?.forEach { candidateDirs.add(Paths.get(it)) }

        if (!SystemInfo.isWindows) {
            if (userHome.isNotEmpty()) {
                // 2. fnm (XDG ~/.local/share/fnm, macOS ~/Library/Application Support/fnm, legacy ~/.fnm)
                val xdgDataHome = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() }
                    ?: Paths.get(userHome, ".local", "share").toString()
                val fnmRoots = listOfNotNull(
                    System.getenv("FNM_DIR")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) },
                    Paths.get(xdgDataHome, "fnm"),
                    Paths.get(userHome, "Library", "Application Support", "fnm"),
                    Paths.get(userHome, ".fnm")
                )
                for (fnmRoot in fnmRoots) {
                    candidateDirs.add(fnmRoot.resolve("aliases/default/bin"))
                    candidateDirs.add(fnmRoot.resolve("current/bin"))
                    collectVersionedBinDirs(fnmRoot.resolve("node-versions"), "installation/bin", candidateDirs)
                }

                // 3. volta / mise / asdf / nvm / n
                candidateDirs.add(Paths.get(userHome, ".volta", "bin"))
                candidateDirs.add(Paths.get(userHome, ".local", "share", "mise", "shims"))
                collectVersionedBinDirs(Paths.get(userHome, ".local", "share", "mise", "installs", "node"), "bin", candidateDirs)
                candidateDirs.add(Paths.get(userHome, ".asdf", "shims"))
                collectVersionedBinDirs(Paths.get(userHome, ".asdf", "installs", "node"), "bin", candidateDirs)
                collectVersionedBinDirs(Paths.get(userHome, ".nvm", "versions", "node"), "bin", candidateDirs)
                candidateDirs.add(Paths.get(userHome, "n", "bin"))
            }
            // 4. Homebrew / MacPorts / n / system
            candidateDirs.add(Paths.get("/opt/homebrew/bin"))
            candidateDirs.add(Paths.get("/usr/local/bin"))
            candidateDirs.add(Paths.get("/opt/local/bin"))
            collectVersionedBinDirs(Paths.get("/usr/local/n/versions/node"), "bin", candidateDirs)
        } else {
            System.getenv("NVM_SYMLINK")?.takeIf { it.isNotBlank() }?.let { candidateDirs.add(Paths.get(it)) }
            System.getenv("ProgramFiles")?.takeIf { it.isNotBlank() }?.let {
                candidateDirs.add(Paths.get(it, "nodejs"))
            }
            System.getenv("APPDATA")?.takeIf { it.isNotBlank() }?.let { appData ->
                candidateDirs.add(Paths.get(appData, "fnm", "aliases", "default"))
                collectVersionedBinDirs(Paths.get(appData, "fnm", "node-versions"), "installation", candidateDirs)
                candidateDirs.add(Paths.get(appData, "npm"))
            }
            if (userHome.isNotEmpty()) {
                candidateDirs.add(Paths.get(userHome, ".volta", "bin"))
                candidateDirs.add(Paths.get(userHome, ".fnm", "aliases", "default"))
                collectVersionedBinDirs(Paths.get(userHome, ".fnm", "node-versions"), "installation", candidateDirs)
                candidateDirs.add(Paths.get(userHome, "AppData", "Roaming", "nvm"))
            }
        }

        return candidateDirs.distinct()
    }

    private fun collectVersionedBinDirs(
        versionsParentDir: Path,
        subBinRelPath: String,
        sink: MutableList<Path>
    ) {
        if (!versionsParentDir.isDirectory()) return
        runCatching {
            Files.list(versionsParentDir).use { stream ->
                stream.filter { it.isDirectory() }
                    .sorted { a, b -> compareSemverDesc(a.fileName.toString(), b.fileName.toString()) }
                    .forEach { verDir ->
                        val binDir = verDir.resolve(subBinRelPath)
                        if (binDir.isDirectory()) {
                            sink.add(binDir)
                        }
                    }
            }
        }
    }

    @JvmStatic
    fun compareSemverDesc(verA: String, verB: String): Int {
        val numsA = Regex("\\d+").findAll(verA).map { it.value.toIntOrNull() ?: 0 }.toList()
        val numsB = Regex("\\d+").findAll(verB).map { it.value.toIntOrNull() ?: 0 }.toList()
        val maxLen = maxOf(numsA.size, numsB.size)
        for (i in 0 until maxLen) {
            val a = numsA.getOrElse(i) { 0 }
            val b = numsB.getOrElse(i) { 0 }
            if (a != b) {
                return b.compareTo(a)
            }
        }
        return verB.compareTo(verA)
    }

    private fun resolveNodeToolExecutable(toolName: String, configuredNodeDir: String? = null): Path {
        val mergedEnvPath = listOfNotNull(
            EnvironmentUtil.getValue("PATH"),
            System.getenv("PATH")
        ).joinToString(File.pathSeparator)

        val userHome = System.getProperty("user.home").orEmpty()
        val candidates = collectCandidateNodeBinDirs(
            userHome = userHome,
            envPath = mergedEnvPath,
            configuredNodeDir = configuredNodeDir
        )

        for (dir in candidates) {
            val file = dir.resolve(toolName)
            if (file.exists() && file.isRegularFile()) {
                return file
            }
        }

        // Fallback: probe user's interactive login shell once (handles custom shell rc managers on macOS/Linux)
        if (!SystemInfo.isWindows) {
            val shellBinDir = probeNodeBinViaLoginShell()
            if (shellBinDir != null) {
                val file = shellBinDir.resolve(toolName)
                if (file.exists() && file.isRegularFile()) {
                    return file
                }
            }
        }

        throw BusinessException(
            "未在系统中找到 $toolName。若使用自定义路径安装 Node.js，可在「Tools -> Yon DevTools -> YonBIP 旗舰版 -> 高级配置 -> Node.js 目录」中指定。"
        )
    }

    private fun probeNodeBinViaLoginShell(): Path? {
        cachedShellProbedNodeBin?.let { return it }
        if (shellProbeAttempted) return null
        shellProbeAttempted = true

        val userShell = System.getenv("SHELL")?.takeIf { it.isNotBlank() } ?: "/bin/zsh"
        return try {
            val proc = ProcessBuilder(userShell, "-ilc", "command -v node")
                .redirectErrorStream(false)
                .start()
            val finished = proc.waitFor(3, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return null
            }
            val lines = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readLines()
            val nodeLine = lines.map { it.trim() }.lastOrNull { it.startsWith("/") && File(it).isFile } ?: return null
            // Resolve symlink/fnm_multishells to permanent installation bin directory
            val realNode = runCatching { Paths.get(nodeLine).toRealPath() }.getOrDefault(Paths.get(nodeLine))
            val binDir = realNode.parent
            if (binDir != null && binDir.isDirectory()) {
                cachedShellProbedNodeBin = binDir
                binDir
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    @JvmStatic
    @JvmOverloads
    fun shouldRetryWithFallbackRegistry(
        exitCode: Int,
        stoppedByUser: Boolean,
        primaryRegistry: String,
        fallbackRegistry: String?,
        projectDisposed: Boolean = false
    ): Boolean {
        if (stoppedByUser || projectDisposed || exitCode == 0) {
            return false
        }
        if (fallbackRegistry.isNullOrBlank()) {
            return false
        }
        return fallbackRegistry.trim().trimEnd('/') != primaryRegistry.trim().trimEnd('/')
    }

    @JvmStatic
    @JvmOverloads
    fun shouldRetryWithFallbackRegistry(
        outcome: BipProcessConsoleRunner.ProcessRunOutcome,
        primaryRegistry: String,
        fallbackRegistry: String?,
        projectDisposed: Boolean = false
    ): Boolean =
        shouldRetryWithFallbackRegistry(
            exitCode = outcome.exitCode,
            stoppedByUser = !outcome.isNormalExit,
            primaryRegistry = primaryRegistry,
            fallbackRegistry = fallbackRegistry,
            projectDisposed = projectDisposed
        )

    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun installFrontendProjectInConsole(
        project: Project,
        feProject: BipFrontendProjectScanner.FeProjectInfo,
        registryPlan: ResolvedNpmRegistryPlan? = null,
        onComplete: ((Int) -> Unit)? = null
    ) {
        installFrontendProjectInConsoleWithOutcome(
            project = project,
            feProject = feProject,
            registryPlan = registryPlan,
            onComplete = if (onComplete != null) {
                { outcome -> onComplete(if (outcome.isNormalExit) outcome.exitCode else -1) }
            } else {
                null
            }
        )
    }

    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun installFrontendProjectInConsoleWithOutcome(
        project: Project,
        feProject: BipFrontendProjectScanner.FeProjectInfo,
        registryPlan: ResolvedNpmRegistryPlan? = null,
        onComplete: ((BipProcessConsoleRunner.ProcessRunOutcome) -> Unit)? = null
    ) {
        val plan = registryPlan ?: resolveNpmRegistryPlan(project)
        // Pass --registry & npm_config_registry directly to npm so Git-tracked project .npmrc files stay clean
        val cmd = buildNpmInstallCommandLine(feProject, project, plan.primaryRegistry)
        BipProcessConsoleRunner.runInRunToolWindowWithProcessOutcome(
            project = project,
            tabTitle = "YonBIP npm install (${feProject.name})",
            commandLine = cmd
        ) { outcome ->
            val fallback = plan.fallbackRegistry
            if (shouldRetryWithFallbackRegistry(
                    outcome = outcome,
                    primaryRegistry = plan.primaryRegistry,
                    fallbackRegistry = fallback,
                    projectDisposed = project.isDisposed
                )
            ) {
                val safeFallback = fallback!!
                UapNotifications.warn(
                    project,
                    "前端源安装未通过，自动切换备用源重试 (${feProject.name})",
                    "主源 ${plan.primaryRegistry} 返回退出码 ${outcome.exitCode}，已切换至 $safeFallback 重试…"
                )
                val retryCmd = buildNpmInstallCommandLine(feProject, project, safeFallback)
                BipProcessConsoleRunner.runInRunToolWindowWithProcessOutcome(
                    project = project,
                    tabTitle = "YonBIP npm install [备用源重试] (${feProject.name})",
                    commandLine = retryCmd,
                    onCompleted = onComplete
                )
            } else {
                onComplete?.invoke(outcome)
            }
        }
    }
}
