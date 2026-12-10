package com.tanner.bip.deps

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.projectRoots.JavaSdk
import com.intellij.openapi.projectRoots.ProjectJdkTable
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.EnvironmentUtil
import com.tanner.base.BusinessException
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Properties
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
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

    data class ResolvedJdk(
        val homePath: Path,
        val featureVersion: Int,
        val differsFromProjectSdk: Boolean
    )

    @JvmStatic
    fun resolveProjectJavaHome(project: Project): Path? {
        return resolveFlagshipJdk(project)?.homePath
    }

    /**
     * YonBIP Flagship V5/V6 (YMS 25.x / Open Liberty / Nashorn 15.x) requires JDK 17+ (recommended JDK 21).
     * Many UAP/NC developers keep JDK 8 as their default IDEA Project SDK, so if the current Project SDK is
     * missing or older than Java 17, we automatically locate an installed JDK 21 (or JDK 17+) from IDEA's
     * `ProjectJdkTable`, OS JVM directories, or IDEA's bundled runtime.
     */
    @JvmStatic
    fun resolveFlagshipJdk(project: Project): ResolvedJdk? {
        val javaSdkType = runCatching { JavaSdk.getInstance() }.getOrNull()
        val projectSdk = runCatching { ProjectRootManager.getInstance(project).projectSdk }.getOrNull()
        val projectSdkHome = projectSdk?.homePath?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }?.takeIf { it.exists() }
        val projectSdkFeature = if (projectSdk != null && javaSdkType != null) {
            javaSdkType.getVersion(projectSdk)?.maxLanguageLevel?.toJavaVersion()?.feature
                ?: projectSdkHome?.let(::readJdkFeatureFromReleaseFile)
        } else {
            projectSdkHome?.let(::readJdkFeatureFromReleaseFile)
        }

        if (projectSdkHome != null && (projectSdkFeature ?: 0) >= 17) {
            return ResolvedJdk(projectSdkHome, projectSdkFeature ?: 21, differsFromProjectSdk = false)
        }

        // 1. Search all JDKs registered in IDEA's ProjectJdkTable (prefer JDK 21 LTS, then other >= 17)
        if (javaSdkType != null) {
            val registered = runCatching {
                ProjectJdkTable.getInstance().getSdksOfType(javaSdkType)
            }.getOrDefault(emptyList())

            val candidates = registered.mapNotNull { sdk ->
                val home = sdk.homePath?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }?.takeIf { it.exists() }
                    ?: return@mapNotNull null
                val feature = javaSdkType.getVersion(sdk)?.maxLanguageLevel?.toJavaVersion()?.feature
                    ?: readJdkFeatureFromReleaseFile(home)
                    ?: return@mapNotNull null
                if (feature >= 17) home to feature else null
            }
            val bestRegistered = pickPreferredJdk17Plus(candidates)
            if (bestRegistered != null) {
                return ResolvedJdk(bestRegistered.first, bestRegistered.second, differsFromProjectSdk = true)
            }
        }

        // 2. Scan standard OS JVM installation locations (e.g. ~/Library/Java/JavaVirtualMachines/zulu-21.jdk)
        val diskCandidates = discoverSystemJdk17PlusHomes()
        val bestDisk = pickPreferredJdk17Plus(diskCandidates)
        if (bestDisk != null) {
            return ResolvedJdk(bestDisk.first, bestDisk.second, differsFromProjectSdk = true)
        }

        // 3. Fallback to IDEA's own runtime JVM (JBR 21 on IDEA 2024.2+) or projectSdkHome
        val currentJvm = System.getProperty("java.home")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
        if (currentJvm != null && currentJvm.exists()) {
            val feature = readJdkFeatureFromReleaseFile(currentJvm) ?: Runtime.version().feature()
            return ResolvedJdk(currentJvm, feature, differsFromProjectSdk = currentJvm != projectSdkHome)
        }
        return projectSdkHome?.let { ResolvedJdk(it, projectSdkFeature ?: 8, differsFromProjectSdk = false) }
    }

    internal fun pickPreferredJdk17Plus(candidates: List<Pair<Path, Int>>): Pair<Path, Int>? {
        if (candidates.isEmpty()) return null
        // Prefer Java 21 LTS first, then 17 LTS, then highest >= 17
        return candidates.sortedWith(
            compareByDescending<Pair<Path, Int>> { it.second == 21 }
                .thenByDescending { it.second == 17 }
                .thenByDescending { it.second }
        ).first()
    }

    internal fun readJdkFeatureFromReleaseFile(jdkHome: Path): Int? {
        val releaseFile = jdkHome.resolve("release")
        if (!releaseFile.isRegularFile()) return null
        return try {
            val props = Properties()
            Files.newBufferedReader(releaseFile).use { props.load(it) }
            val rawVer = props.getProperty("JAVA_VERSION")?.trim()?.trim('"').orEmpty()
            parseJavaFeatureVersion(rawVer)
        } catch (_: Exception) {
            null
        }
    }

    internal fun parseJavaFeatureVersion(rawVersion: String): Int? {
        if (rawVersion.isBlank()) return null
        val parts = rawVersion.split('.', '_', '-', '+').filter { it.isNotBlank() }
        if (parts.isEmpty()) return null
        val first = parts[0].toIntOrNull() ?: return null
        return if (first == 1 && parts.size > 1) parts[1].toIntOrNull() else first
    }

    internal fun discoverSystemJdk17PlusHomes(): List<Pair<Path, Int>> {
        val roots = mutableListOf<Path>()
        val userHome = System.getProperty("user.home").orEmpty()
        when {
            SystemInfo.isMac -> {
                if (userHome.isNotEmpty()) {
                    roots.add(Paths.get(userHome, "Library/Java/JavaVirtualMachines"))
                    roots.add(Paths.get(userHome, ".sdkman/candidates/java"))
                }
                roots.add(Paths.get("/Library/Java/JavaVirtualMachines"))
                roots.add(Paths.get("/opt/homebrew/Cellar/openjdk@21"))
                roots.add(Paths.get("/opt/homebrew/Cellar/openjdk@17"))
            }
            SystemInfo.isWindows -> {
                listOfNotNull(System.getenv("ProgramFiles"), System.getenv("LocalAppData"))
                    .filter { it.isNotBlank() }
                    .forEach { base ->
                        roots.add(Paths.get(base, "Java"))
                        roots.add(Paths.get(base, "Zulu"))
                        roots.add(Paths.get(base, "Eclipse Adoptium"))
                        roots.add(Paths.get(base, "BellSoft"))
                    }
            }
            else -> {
                if (userHome.isNotEmpty()) {
                    roots.add(Paths.get(userHome, ".sdkman/candidates/java"))
                }
                roots.add(Paths.get("/usr/lib/jvm"))
            }
        }

        val found = mutableListOf<Pair<Path, Int>>()
        val javaBinName = if (SystemInfo.isWindows) "java.exe" else "java"
        for (root in roots) {
            if (!root.isDirectory()) continue
            runCatching {
                Files.list(root).use { children ->
                    children.filter { it.isDirectory() && !it.fileName.toString().startsWith(".") }.forEach { dir ->
                        val homeCandidate = if (SystemInfo.isMac && dir.resolve("Contents/Home").isDirectory()) {
                            dir.resolve("Contents/Home")
                        } else {
                            dir
                        }
                        if (homeCandidate.resolve("bin").resolve(javaBinName).isRegularFile()) {
                            val feature = readJdkFeatureFromReleaseFile(homeCandidate)
                            if (feature != null && feature >= 17) {
                                found.add(homeCandidate to feature)
                            }
                        }
                    }
                }
            }
        }
        return found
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
