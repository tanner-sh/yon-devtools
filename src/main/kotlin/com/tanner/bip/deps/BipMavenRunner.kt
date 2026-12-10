package com.tanner.bip.deps

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.SystemInfo
import com.tanner.base.BusinessException
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile

object BipMavenRunner {

    @JvmStatic
    @Throws(BusinessException::class)
    fun buildMavenCommandLine(
        project: Project,
        workingDirectory: Path,
        arguments: List<String>,
        explicitSettingsXml: Path? = null
    ): GeneralCommandLine {
        val mvnExe = resolveMavenExecutable(project, workingDirectory)
        val settingsXml = explicitSettingsXml
            ?: BipIdeaMavenBridge.getProjectUserSettingsFile(project)?.takeIf { it.isRegularFile() }
            ?: BipMavenSettingsService.resolveProjectSettingsXmlPath(project).takeIf { it.isRegularFile() }

        val fullArgs = buildList {
            if (settingsXml != null && arguments.none { it == "-s" || it == "--settings" }) {
                add("-s")
                add(settingsXml.toAbsolutePath().toString())
            }
            addAll(arguments)
        }

        val cmd = GeneralCommandLine(mvnExe.toAbsolutePath().toString())
            .withWorkDirectory(workingDirectory.toFile())
            .withParameters(fullArgs)

        resolveProjectJavaHome(project)?.let { javaHome ->
            cmd.withEnvironment("JAVA_HOME", javaHome.toAbsolutePath().toString())
            val existingPath = System.getenv("PATH").orEmpty()
            val javaBin = javaHome.resolve("bin").toAbsolutePath().toString()
            cmd.withEnvironment("PATH", "$javaBin${File.pathSeparator}$existingPath")
        }
        return cmd
    }

    @JvmStatic
    fun resolveProjectJavaHome(project: Project): Path? {
        val sdkHome = ProjectRootManager.getInstance(project).projectSdk?.homePath
        if (!sdkHome.isNullOrBlank()) {
            val p = Paths.get(sdkHome)
            if (p.exists()) return p
        }
        val currentJvm = System.getProperty("java.home")
        return currentJvm?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
    }

    @JvmStatic
    fun resolveLocalMavenRepository(project: Project): Path {
        BipIdeaMavenBridge.resolveConfiguredLocalRepository(project)?.let { return it }
        val home = System.getProperty("user.home").orEmpty()
        return Paths.get(home, ".m2", "repository")
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun resolveMavenExecutable(project: Project, workingDirectory: Path): Path {
        val wrapperName = if (SystemInfo.isWindows) "mvnw.cmd" else "mvnw"
        var cursor: Path? = workingDirectory.toAbsolutePath()
        while (cursor != null) {
            val wrapper = cursor.resolve(wrapperName)
            if (wrapper.isRegularFile()) {
                return wrapper
            }
            if (cursor.toString() == project.basePath) break
            cursor = cursor.parent
        }

        val exeName = if (SystemInfo.isWindows) "mvn.cmd" else "mvn"

        // 1. IDEA configured Maven Home
        BipIdeaMavenBridge.resolveIdeaMavenHome(project)?.let { home ->
            val bin = home.resolve("bin").resolve(exeName)
            if (bin.isRegularFile()) return bin
        }

        // 2. IDEA bundled maven3 inside plugins/maven/lib/maven3
        runCatching {
            val pluginsDir = Paths.get(PathManager.getPluginsPath())
            val bundledPluginDir = Paths.get(PathManager.getPreInstalledPluginsPath())
            for (root in listOf(bundledPluginDir, pluginsDir)) {
                val candidate = root.resolve("maven").resolve("lib").resolve("maven3").resolve("bin").resolve(exeName)
                if (candidate.isRegularFile()) return candidate
            }
        }

        // 3. MAVEN_HOME / M2_HOME / common Unix paths / system PATH
        for (envKey in listOf("MAVEN_HOME", "M2_HOME")) {
            val envHome = System.getenv(envKey)?.trim().orEmpty()
            if (envHome.isNotEmpty()) {
                val candidate = Paths.get(envHome, "bin", exeName)
                if (candidate.isRegularFile()) return candidate
            }
        }

        val pathDirs = buildList {
            System.getenv("PATH")?.split(File.pathSeparator)?.filter { it.isNotBlank() }?.let { addAll(it) }
            if (!SystemInfo.isWindows) {
                add("/opt/homebrew/bin")
                add("/usr/local/bin")
            }
        }
        for (dir in pathDirs) {
            val candidate = Paths.get(dir, exeName)
            if (candidate.isRegularFile() && Files.isExecutable(candidate)) {
                return candidate
            }
        }

        throw BusinessException("未找到可用的 Maven 可执行文件 (mvn)，请在 IDEA Settings -> Build Tools -> Maven 中检查 Maven 主目录配置")
    }
}
