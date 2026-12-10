package com.tanner.bip.deps

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.tanner.base.BusinessException
import com.tanner.bip.config.BipProjectSettings
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

object BipFrontendDepsService {

    const val NPMRC_FILE_NAME: String = ".npmrc"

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
    @Throws(BusinessException::class)
    fun buildNpmInstallCommandLine(feProject: BipFrontendProjectScanner.FeProjectInfo): GeneralCommandLine {
        val npmExe = resolveNpmExecutable()
        val args = mutableListOf("install", "--legacy-peer-deps")
        return createIsolatedNodeCommandLine(npmExe, feProject.directory, args)
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun buildNpmScriptCommandLine(
        feDirectory: Path,
        scriptName: String,
        extraArgs: List<String> = emptyList()
    ): GeneralCommandLine {
        val npmExe = resolveNpmExecutable()
        val args = buildList {
            add("run")
            add(scriptName)
            if (extraArgs.isNotEmpty()) {
                add("--")
                addAll(extraArgs)
            }
        }
        return createIsolatedNodeCommandLine(npmExe, feDirectory, args)
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun resolveNpmExecutable(): Path = resolveNodeToolExecutable(if (SystemInfo.isWindows) "npm.cmd" else "npm")

    @JvmStatic
    @Throws(BusinessException::class)
    fun resolveNodeExecutable(): Path = resolveNodeToolExecutable(if (SystemInfo.isWindows) "node.exe" else "node")

    private fun createIsolatedNodeCommandLine(
        executable: Path,
        workingDir: Path,
        args: List<String>
    ): GeneralCommandLine {
        val binDir = executable.parent?.toAbsolutePath()?.toString().orEmpty()
        val existingPath = System.getenv("PATH").orEmpty()
        val mergedPath = if (binDir.isNotEmpty()) "$binDir${File.pathSeparator}$existingPath" else existingPath
        return GeneralCommandLine(executable.toAbsolutePath().toString())
            .withWorkDirectory(workingDir.toFile())
            .withParameters(args)
            .withEnvironment("PATH", mergedPath)
            .withEnvironment("NODE_TLS_REJECT_UNAUTHORIZED", "0")
    }

    private fun resolveNodeToolExecutable(toolName: String): Path {
        val candidateDirs = mutableListOf<Path>()
        System.getenv("PATH")?.split(File.pathSeparator)
            ?.filter { it.isNotBlank() }
            ?.forEach { candidateDirs.add(Paths.get(it)) }

        val userHome = System.getProperty("user.home").orEmpty()
        if (!SystemInfo.isWindows) {
            candidateDirs.add(Paths.get("/opt/homebrew/bin"))
            candidateDirs.add(Paths.get("/usr/local/bin"))
            if (userHome.isNotEmpty()) {
                candidateDirs.add(Paths.get(userHome, ".volta", "bin"))
                candidateDirs.add(Paths.get(userHome, ".fnm", "current", "bin"))
                val nvmDir = Paths.get(userHome, ".nvm", "versions", "node")
                if (nvmDir.isDirectory()) {
                    runCatching {
                        Files.list(nvmDir).use { stream ->
                            stream.filter { it.isDirectory() }
                                .sorted(Comparator.reverseOrder())
                                .forEach { verDir -> candidateDirs.add(verDir.resolve("bin")) }
                        }
                    }
                }
            }
        } else {
            System.getenv("ProgramFiles")?.takeIf { it.isNotBlank() }?.let {
                candidateDirs.add(Paths.get(it, "nodejs"))
            }
            if (userHome.isNotEmpty()) {
                candidateDirs.add(Paths.get(userHome, "AppData", "Roaming", "nvm"))
                candidateDirs.add(Paths.get(userHome, ".volta", "bin"))
            }
        }

        for (dir in candidateDirs.distinct()) {
            val file = dir.resolve(toolName)
            if (file.exists() && file.isRegularFile()) {
                return file
            }
        }

        throw BusinessException("未在系统中找到 $toolName，请确认本机已安装 Node.js")
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun installFrontendProjectInConsole(
        project: Project,
        feProject: BipFrontendProjectScanner.FeProjectInfo,
        onComplete: ((Int) -> Unit)? = null
    ) {
        val registryUrl = BipProjectSettings.getInstance(project).state.npmRegistryUrl
        upsertProjectNpmrc(feProject.directory, registryUrl)
        val cmd = buildNpmInstallCommandLine(feProject)
        BipProcessConsoleRunner.runInRunToolWindow(
            project = project,
            tabTitle = "YonBIP npm install (${feProject.name})",
            commandLine = cmd,
            onFinished = onComplete
        )
    }
}
