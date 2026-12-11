package com.tanner.bip.deps

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.EnvironmentUtil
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

        val javaHome = resolveProjectJavaHome(project)
        if (javaHome != null) {
            cmd.withEnvironment("JAVA_HOME", javaHome.toAbsolutePath().toString())
        }
        val mergedPath = buildMergedEnvPath(
            javaHome = javaHome,
            loginShellPath = EnvironmentUtil.getValue("PATH"),
            processEnvPath = System.getenv("PATH")
        )
        if (mergedPath.isNotEmpty()) {
            cmd.withEnvironment("PATH", mergedPath)
        }
        return cmd
    }

    @JvmStatic
    @JvmOverloads
    fun buildMergedEnvPath(
        javaHome: Path?,
        loginShellPath: String? = EnvironmentUtil.getValue("PATH"),
        processEnvPath: String? = System.getenv("PATH"),
        isWindows: Boolean = SystemInfo.isWindows
    ): String {
        val segments = LinkedHashSet<String>()
        javaHome?.resolve("bin")?.toAbsolutePath()?.toString()?.takeIf { it.isNotEmpty() }?.let(segments::add)
        loginShellPath?.split(File.pathSeparator)?.filter { it.isNotBlank() }?.forEach(segments::add)
        processEnvPath?.split(File.pathSeparator)?.filter { it.isNotBlank() }?.forEach(segments::add)
        if (!isWindows) {
            segments.add("/opt/homebrew/bin")
            segments.add("/usr/local/bin")
        }
        return segments.joinToString(File.pathSeparator)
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

        // 2. IDEA bundled maven3 inside plugins/maven or plugins/maven-plugin (IDEA 2025.3+/2026.x)
        runCatching {
            val pluginsDir = Paths.get(PathManager.getPluginsPath())
            val bundledPluginDir = Paths.get(PathManager.getPreInstalledPluginsPath())
            for (root in listOf(bundledPluginDir, pluginsDir)) {
                for (pluginFolder in listOf("maven", "maven-plugin")) {
                    val candidate = root.resolve(pluginFolder).resolve("lib").resolve("maven3").resolve("bin").resolve(exeName)
                    if (candidate.isRegularFile()) return candidate
                }
            }
        }

        // 3. MAVEN_HOME / M2_HOME / SDKMAN / common Unix paths / IDEA login PATH / system PATH
        for (envKey in listOf("MAVEN_HOME", "M2_HOME")) {
            val envHome = (EnvironmentUtil.getValue(envKey) ?: System.getenv(envKey))?.trim().orEmpty()
            if (envHome.isNotEmpty()) {
                val candidate = Paths.get(envHome, "bin", exeName)
                if (candidate.isRegularFile()) return candidate
            }
        }

        val userHome = System.getProperty("user.home").orEmpty()
        val pathDirs = buildList {
            EnvironmentUtil.getValue("PATH")?.split(File.pathSeparator)?.filter { it.isNotBlank() }?.let { addAll(it) }
            System.getenv("PATH")?.split(File.pathSeparator)?.filter { it.isNotBlank() }?.let { addAll(it) }
            if (!SystemInfo.isWindows) {
                if (userHome.isNotEmpty()) {
                    add(Paths.get(userHome, ".sdkman/candidates/maven/current/bin").toString())
                    add(Paths.get(userHome, ".local/share/mise/shims").toString())
                    add(Paths.get(userHome, ".asdf/shims").toString())
                }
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
