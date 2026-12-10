package com.tanner.bip.deps

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.EnvironmentUtil
import com.tanner.base.BusinessException
import com.tanner.bip.config.BipProjectSettings
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

object BipFrontendDepsService {

    const val NPMRC_FILE_NAME: String = ".npmrc"

    @Volatile
    private var cachedShellProbedNodeBin: Path? = null

    @Volatile
    private var shellProbeAttempted: Boolean = false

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
        project: Project? = null
    ): GeneralCommandLine {
        val configuredDir = project?.let { BipProjectSettings.getInstance(it).state.nodeBinDirectoryPath }
        val npmExe = resolveNpmExecutable(configuredDir)
        val args = listOf("install", "--legacy-peer-deps")
        return createIsolatedNodeCommandLine(npmExe, feProject.directory, args, configuredDir)
    }

    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun buildNpmScriptCommandLine(
        feDirectory: Path,
        scriptName: String,
        extraArgs: List<String> = emptyList(),
        project: Project? = null
    ): GeneralCommandLine {
        val configuredDir = project?.let { BipProjectSettings.getInstance(it).state.nodeBinDirectoryPath }
        val npmExe = resolveNpmExecutable(configuredDir)
        val args = buildList {
            add("run")
            add(scriptName)
            if (extraArgs.isNotEmpty()) {
                add("--")
                addAll(extraArgs)
            }
        }
        return createIsolatedNodeCommandLine(npmExe, feDirectory, args, configuredDir)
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

    internal fun createIsolatedNodeCommandLine(
        executable: Path,
        workingDir: Path,
        args: List<String>,
        configuredNodeDir: String? = null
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
        return GeneralCommandLine(executable.toAbsolutePath().toString())
            .withWorkDirectory(workingDir.toFile())
            .withParameters(args)
            .withEnvironment("PATH", mergedPath)
            .withEnvironment("NODE_TLS_REJECT_UNAUTHORIZED", "0")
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
    @Throws(BusinessException::class)
    fun installFrontendProjectInConsole(
        project: Project,
        feProject: BipFrontendProjectScanner.FeProjectInfo,
        onComplete: ((Int) -> Unit)? = null
    ) {
        val registryUrl = BipProjectSettings.getInstance(project).effectiveNpmRegistryUrl(project)
        upsertProjectNpmrc(feProject.directory, registryUrl)
        val cmd = buildNpmInstallCommandLine(feProject, project)
        BipProcessConsoleRunner.runInRunToolWindow(
            project = project,
            tabTitle = "YonBIP npm install (${feProject.name})",
            commandLine = cmd,
            onFinished = onComplete
        )
    }
}
