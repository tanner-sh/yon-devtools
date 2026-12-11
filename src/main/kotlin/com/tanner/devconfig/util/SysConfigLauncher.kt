package com.tanner.devconfig.util

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.projectRoots.JavaSdk
import com.intellij.openapi.projectRoots.JavaSdkType
import com.intellij.openapi.projectRoots.JavaSdkVersion
import com.intellij.openapi.projectRoots.ProjectJdkTable
import com.intellij.openapi.projectRoots.Sdk
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.util.lang.JavaVersion
import com.tanner.base.BusinessException
import com.tanner.debug.util.CreatApplicationConfigurationUtil
import com.tanner.ui.UapNotifications
import java.awt.Component
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path

/**
 * Cross-platform launcher for UAP / NC6x / NCC / YonBIP (Classic) `sysConfig` GUI tool.
 *
 * Bypasses fragile `.sh` / `.bat` wrappers (which may be missing on cross-OS copies, lack `+x` permissions,
 * or hardcode stale `JAVA_HOME` paths) by invoking `${NC_HOME}/ant/lib/ant-launcher.jar` against
 * `${NC_HOME}/bin/buildmisc.xml` directly using an automatically discovered JDK 7/8 runtime.
 */
object SysConfigLauncher {

    private const val SAVED_SYSCONFIG_JDK_KEY = "yon.devtools.sysconfig.jdkHome"
    private val SCRIPT_JAVA_HOME_REGEX = Regex(
        """(?m)^\s*(?:export\s+JAVA_HOME|set\s+"?JAVA_HOME"?)\s*=\s*"?([^"\r\n#]+)"?\s*$"""
    )

    data class ResolvedJdk(
        val homeDir: Path,
        val javaExecutable: Path,
        val featureVersion: Int,
        val sourceDescription: String
    )

    @JvmStatic
    @JvmOverloads
    fun launch(
        project: Project?,
        rawHomePath: String?,
        parentComponent: Component? = null,
        onExited: (() -> Unit)? = null
    ) {
        val trimmedHome = rawHomePath?.trim().orEmpty()
        if (trimmedHome.isEmpty()) {
            UapNotifications.notifyMissingNcHome(project, "请先配置 NC Home 目录后再启动 SysConfig")
            return
        }
        val homeDir = Path.of(trimmedHome).toAbsolutePath().normalize()
        if (!Files.isDirectory(homeDir)) {
            UapNotifications.notifyMissingNcHome(project, "当前配置的 NC Home 目录不存在：$trimmedHome")
            return
        }

        val buildMiscXml = homeDir.resolve("bin").resolve("buildmisc.xml")
        val antLauncherJar = homeDir.resolve("ant").resolve("lib").resolve("ant-launcher.jar")
        if (!Files.isRegularFile(buildMiscXml) || !Files.isRegularFile(antLauncherJar)) {
            val isYmsHome = Files.isDirectory(homeDir.resolve("WEB-INF")) && !Files.isDirectory(homeDir.resolve("ant"))
            val detail = if (isYmsHome) {
                "检测到当前目录为 YonBIP 旗舰版 (YMS) 微服务目录，不包含传统 UAP SysConfig 工具；请在 YonBIP 旗舰版配置页维护联调环境。"
            } else {
                "未在 $homeDir 下找到 bin/buildmisc.xml 或 ant/lib/ant-launcher.jar，请确认 NC Home 是否完整。"
            }
            UapNotifications.warn(project, "无法启动 SysConfig", detail)
            return
        }

        val resolvedJdk = resolveCompatibleJdk(project, homeDir)
            ?: promptUserForCompatibleJdk(project, parentComponent)
            ?: return

        try {
            cleanFirstInstallMarkers(homeDir)
            val commandLine = buildCommandLine(homeDir, resolvedJdk)
            val handler = OSProcessHandler(commandLine)
            handler.addProcessListener(object : ProcessListener {
                override fun processTerminated(event: ProcessEvent) {
                    ApplicationManager.getApplication().invokeLater({
                        val propXmlPath = homeDir.resolve("ierp").resolve("bin").resolve("prop.xml")
                        if (Files.exists(propXmlPath)) {
                            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(propXmlPath)?.refresh(true, false)
                        }
                        if (project != null && !project.isDisposed) {
                            runCatching { CreatApplicationConfigurationUtil.update(project) }
                        }
                        onExited?.invoke()
                    }, ModalityState.any())
                }
            })
            handler.startNotify()
            UapNotifications.info(
                project,
                "已启动 SysConfig",
                "使用 ${resolvedJdk.sourceDescription} (Java ${resolvedJdk.featureVersion})，保存并关闭 SysConfig 窗口后将自动刷新数据源配置。"
            )
        } catch (e: Exception) {
            val message = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            UapNotifications.error(project, "启动 SysConfig 失败", message)
        }
    }

    @JvmStatic
    fun resolveCompatibleJdk(project: Project?, homeDir: Path): ResolvedJdk? {
        // 1. Saved user-selected SysConfig JDK
        val savedPath = runCatching {
            PropertiesComponent.getInstance().getValue(SAVED_SYSCONFIG_JDK_KEY)
        }.getOrNull()
        inspectJdkDirectory(savedPath, "已保存的 SysConfig JDK", maxFeature = 11)?.let { return it }

        // 2. Project SDK & Module SDKs (prefer Java 7 / 8)
        if (project != null && !project.isDisposed) {
            val projectSdk = runCatching { ProjectRootManager.getInstance(project).projectSdk }.getOrNull()
            inspectIdeaSdk(projectSdk, "项目 SDK", maxFeature = 8)?.let { return it }

            val moduleSdks = runCatching {
                ModuleManager.getInstance(project).modules.mapNotNull { ModuleRootManager.getInstance(it).sdk }
            }.getOrDefault(emptyList())
            for (sdk in moduleSdks) {
                inspectIdeaSdk(sdk, "模块 SDK", maxFeature = 8)?.let { return it }
            }
        }

        // 3. Registered IDE JDKs in ProjectJdkTable (prefer Java 8, then Java 7)
        val registeredJdks = runCatching {
            ProjectJdkTable.getInstance().allJdks.toList()
        }.getOrDefault(emptyList())
        val compatibleRegistered = registeredJdks
            .mapNotNull { inspectIdeaSdk(it, "IDE JDK (${it.name})", maxFeature = 8) }
            .sortedByDescending { if (it.featureVersion == 8) 100 else it.featureVersion }
        if (compatibleRegistered.isNotEmpty()) {
            return compatibleRegistered.first()
        }

        // 4. Bundled ${NC_HOME}/ufjdk (only if OS matches current platform and binary is runnable)
        val ufjdk = homeDir.resolve("ufjdk")
        if (isBundledUfjdkCompatibleWithCurrentOs(ufjdk)) {
            inspectJdkDirectory(ufjdk.toString(), "Home 内置 ufjdk", maxFeature = 8)?.let { return it }
        }

        // 5. JAVA_HOME explicitly configured inside bin/sysConfig.sh or bin/sysConfig.bat
        extractScriptConfiguredJavaHome(homeDir)?.let { scriptJdkPath ->
            inspectJdkDirectory(scriptJdkPath, "sysConfig 脚本配置的 JDK", maxFeature = 11)?.let { return it }
        }

        // 6. System JAVA_HOME environment variable (if Java 7/8/11)
        System.getenv("JAVA_HOME")?.let { envJavaHome ->
            inspectJdkDirectory(envJavaHome, "环境变量 JAVA_HOME", maxFeature = 11)?.let { return it }
        }

        // 7. Standard OS JVM installation directories (prefer Java 8, then Java 7)
        discoverSystemCompatibleJdk(maxFeature = 8)?.let { return it }

        // 8. Fallback to Java 11 in Project SDK / IDE JDK table if no Java 7/8 exists (-XX:MaxPermSize still accepted up to JDK 16)
        if (project != null && !project.isDisposed) {
            val projectSdk = runCatching { ProjectRootManager.getInstance(project).projectSdk }.getOrNull()
            inspectIdeaSdk(projectSdk, "项目 SDK", maxFeature = 11)?.let { return it }
        }
        registeredJdks
            .mapNotNull { inspectIdeaSdk(it, "IDE JDK (${it.name})", maxFeature = 11) }
            .firstOrNull()?.let { return it }

        return null
    }

    @JvmStatic
    fun buildCommandLine(homeDir: Path, jdk: ResolvedJdk): GeneralCommandLine {
        val normalizedHome = homeDir.toAbsolutePath().normalize()
        val binDir = normalizedHome.resolve("bin")
        val buildMiscXml = binDir.resolve("buildmisc.xml")
        val antHome = normalizedHome.resolve("ant")
        val antLauncherJar = antHome.resolve("lib").resolve("ant-launcher.jar")

        if (!Files.isRegularFile(buildMiscXml) || !Files.isRegularFile(antLauncherJar)) {
            throw BusinessException("NC Home 缺少 bin/buildmisc.xml 或 ant/lib/ant-launcher.jar")
        }

        val classpathEntries = ArrayList<String>(4)
        val starterJar = normalizedHome.resolve("starter.jar")
        if (Files.isRegularFile(starterJar)) {
            classpathEntries.add(starterJar.toString())
        }
        val toolsJar = jdk.homeDir.resolve("lib").resolve("tools.jar")
        if (Files.isRegularFile(toolsJar)) {
            classpathEntries.add(toolsJar.toString())
        }
        classpathEntries.add(antLauncherJar.toString())
        val securityJar = normalizedHome.resolve("lib").resolve("cnytiruces.jar")
        if (Files.isRegularFile(securityJar)) {
            classpathEntries.add(securityJar.toString())
        }
        val joinedClasspath = classpathEntries.joinToString(File.pathSeparator)

        val cmd = GeneralCommandLine(jdk.javaExecutable.toString())
        cmd.withWorkDirectory(binDir.toFile())
        cmd.charset = Charset.defaultCharset()
        cmd.addParameter("-Xmx512m")
        if (jdk.featureVersion <= 8) {
            cmd.addParameter("-XX:MaxPermSize=256m")
        }
        cmd.addParameters("-cp", joinedClasspath)
        cmd.addParameter("org.apache.tools.ant.launch.Launcher")
        cmd.addParameters("-buildfile", buildMiscXml.toString())

        // Generate missing Client applet login jar on first launch (matches uapSetupCmdLine)
        val jarVersionConf = normalizedHome.resolve("ierp").resolve("bin").resolve("jarversion.ini")
        if (Files.isRegularFile(jarVersionConf)) {
            val loginVersion = runCatching { Files.readString(jarVersionConf).trim() }.getOrDefault("")
            if (loginVersion.isNotEmpty()) {
                val loginJarDir = normalizedHome.resolve("webapps").resolve("nc_web").resolve("Client").resolve("appletjar")
                val loginJar = loginJarDir.resolve(loginVersion)
                if (!Files.isRegularFile(loginJar)) {
                    cmd.addParameter("gen.Login.jar")
                    cmd.addParameter("-DNcloginjarpath=$loginJarDir")
                    cmd.addParameter("-DNcloginjarversion=$loginVersion")
                }
            }
        }

        cmd.addParameter("sysConfig")
        cmd.addParameter("-DJAVA_HOME=${jdk.homeDir}")
        cmd.addParameter("-Dnc.home=$normalizedHome")
        cmd.addParameter("-Dapp.server=uas")
        cmd.addParameter("-Dusemaster=true")

        cmd.environment["JAVA_HOME"] = jdk.homeDir.toString()
        cmd.environment["NC_HOME"] = normalizedHome.toString()
        cmd.environment["ANT_HOME"] = antHome.toString()
        cmd.environment["TOMCAT_HOME"] = normalizedHome.toString()
        cmd.environment["NC_CLASSPATH"] = joinedClasspath
        return cmd
    }

    @JvmStatic
    fun isBundledUfjdkCompatibleWithCurrentOs(ufjdkDir: Path): Boolean {
        val javaExec = resolveJavaExecutable(ufjdkDir) ?: return false
        if (!SystemInfo.isWindows && !Files.isExecutable(javaExec)) {
            return false
        }
        val releaseFile = ufjdkDir.resolve("release")
        if (!Files.isRegularFile(releaseFile)) {
            return true
        }
        val releaseContent = runCatching { Files.readString(releaseFile) }.getOrDefault("")
        val osLine = releaseContent.lineSequence()
            .firstOrNull { it.trim().startsWith("OS_NAME=") }
            ?.lowercase()
            ?: return true

        return when {
            SystemInfo.isWindows -> osLine.contains("windows")
            SystemInfo.isMac -> osLine.contains("darwin") || osLine.contains("mac")
            SystemInfo.isLinux -> osLine.contains("linux")
            else -> false
        }
    }

    @JvmStatic
    fun extractScriptConfiguredJavaHome(homeDir: Path): String? {
        val scriptNames = if (SystemInfo.isWindows) {
            listOf("sysConfig.bat", "uapSetupCmdLine.bat", "sysConfig.sh", "uapSetupCmdLine.sh")
        } else {
            listOf("sysConfig.sh", "uapSetupCmdLine.sh", "sysConfig.bat", "uapSetupCmdLine.bat")
        }
        for (name in scriptNames) {
            val script = homeDir.resolve("bin").resolve(name)
            if (!Files.isRegularFile(script)) continue
            val text = runCatching {
                Files.readString(script, Charset.forName("GBK"))
            }.getOrNull() ?: continue
            val match = SCRIPT_JAVA_HOME_REGEX.find(text) ?: continue
            val candidate = match.groupValues[1].trim()
            if (candidate.isNotEmpty() && !candidate.contains("$") && !candidate.contains("%")) {
                val path = runCatching { Path.of(candidate) }.getOrNull()
                if (path != null && resolveJavaExecutable(path) != null) {
                    return path.toAbsolutePath().normalize().toString()
                }
            }
        }
        return null
    }

    @JvmStatic
    fun inspectJdkDirectory(rawJdkHome: String?, sourceDescription: String, maxFeature: Int = 8): ResolvedJdk? {
        val trimmed = rawJdkHome?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val rawPath = runCatching { Path.of(trimmed).toAbsolutePath().normalize() }.getOrNull() ?: return null
        // Support selecting a macOS .jdk bundle root ( containing Contents/Home )
        val jdkHome = if (Files.isDirectory(rawPath.resolve("Contents").resolve("Home"))) {
            rawPath.resolve("Contents").resolve("Home")
        } else {
            rawPath
        }
        val javaExec = resolveJavaExecutable(jdkHome) ?: return null
        if (!SystemInfo.isWindows && !Files.isExecutable(javaExec)) {
            return null
        }
        val feature = detectJdkFeatureVersion(jdkHome) ?: return null
        if (feature !in 7..maxFeature) {
            return null
        }
        return ResolvedJdk(jdkHome, javaExec, feature, sourceDescription)
    }

    private fun inspectIdeaSdk(sdk: Sdk?, sourceDescription: String, maxFeature: Int): ResolvedJdk? {
        if (sdk == null || sdk.sdkType !is JavaSdkType) return null
        val homePath = sdk.homePath ?: return null
        val declaredFeature = JavaSdkVersion.fromVersionString(sdk.versionString.orEmpty())
            ?.maxLanguageLevel
            ?.toJavaVersion()
            ?.feature
        val resolved = inspectJdkDirectory(homePath, sourceDescription, maxFeature = maxFeature)
        if (resolved != null) {
            return resolved
        }
        if (declaredFeature != null && declaredFeature in 7..maxFeature) {
            val dir = runCatching { Path.of(homePath).toAbsolutePath().normalize() }.getOrNull() ?: return null
            val javaExec = resolveJavaExecutable(dir) ?: return null
            return ResolvedJdk(dir, javaExec, declaredFeature, sourceDescription)
        }
        return null
    }

    private fun detectJdkFeatureVersion(jdkHome: Path): Int? {
        // 1. Fast path via release file
        val releaseFile = jdkHome.resolve("release")
        if (Files.isRegularFile(releaseFile)) {
            val versionLine = runCatching { Files.readString(releaseFile) }.getOrDefault("")
                .lineSequence()
                .firstOrNull { it.trim().startsWith("JAVA_VERSION=") }
            if (versionLine != null) {
                val rawVer = versionLine.substringAfter('=').trim().trim('"')
                JavaVersion.tryParse(rawVer)?.feature?.let { return it }
            }
        }
        // 2. IntelliJ JavaSdk probe
        runCatching {
            JavaSdk.getInstance().getVersionString(jdkHome.toString())
        }.getOrNull()?.let { verStr ->
            JavaSdkVersion.fromVersionString(verStr)?.maxLanguageLevel?.toJavaVersion()?.feature?.let { return it }
            JavaVersion.tryParse(verStr)?.feature?.let { return it }
        }
        // 3. Directory name heuristic or rt.jar presence (JDK 7/8 always ships jre/lib/rt.jar or lib/tools.jar)
        if (Files.isRegularFile(jdkHome.resolve("jre").resolve("lib").resolve("rt.jar"))) {
            val name = jdkHome.toString()
            return if (name.contains("1.7") || name.contains("jdk7", ignoreCase = true)) 7 else 8
        }
        return null
    }

    private fun resolveJavaExecutable(jdkHome: Path): Path? {
        val exeName = if (SystemInfo.isWindows) "java.exe" else "java"
        val primary = jdkHome.resolve("bin").resolve(exeName)
        if (Files.isRegularFile(primary)) return primary
        val jreBin = jdkHome.resolve("jre").resolve("bin").resolve(exeName)
        if (Files.isRegularFile(jreBin)) return jreBin
        return null
    }

    private fun cleanFirstInstallMarkers(homeDir: Path) {
        runCatching { Files.deleteIfExists(homeDir.resolve(".newInstall")) }
        runCatching { Files.deleteIfExists(homeDir.resolve(".needDeployEjb")) }
    }

    private fun discoverSystemCompatibleJdk(maxFeature: Int): ResolvedJdk? {
        val roots = mutableListOf<Path>()
        val userHome = System.getProperty("user.home").orEmpty()
        when {
            SystemInfo.isMac -> {
                if (userHome.isNotEmpty()) {
                    roots.add(Path.of(userHome, "Library/Java/JavaVirtualMachines"))
                    roots.add(Path.of(userHome, ".sdkman/candidates/java"))
                }
                roots.add(Path.of("/Library/Java/JavaVirtualMachines"))
            }
            SystemInfo.isWindows -> {
                listOfNotNull(System.getenv("ProgramFiles"), System.getenv("ProgramFiles(x86)"), System.getenv("LocalAppData"))
                    .filter { it.isNotBlank() }
                    .forEach { base ->
                        roots.add(Path.of(base, "Java"))
                        roots.add(Path.of(base, "Zulu"))
                        roots.add(Path.of(base, "Eclipse Adoptium"))
                        roots.add(Path.of(base, "BellSoft"))
                    }
            }
            else -> {
                if (userHome.isNotEmpty()) {
                    roots.add(Path.of(userHome, ".sdkman/candidates/java"))
                }
                roots.add(Path.of("/usr/lib/jvm"))
            }
        }
        val candidates = mutableListOf<ResolvedJdk>()
        for (root in roots) {
            if (!Files.isDirectory(root)) continue
            runCatching {
                Files.list(root).use { children ->
                    children.filter { Files.isDirectory(it) && !it.fileName.toString().startsWith(".") }.forEach { dir ->
                        inspectJdkDirectory(dir.toString(), "系统 JDK 目录 (${dir.fileName})", maxFeature = maxFeature)?.let {
                            candidates.add(it)
                        }
                    }
                }
            }
        }
        return candidates
            .sortedByDescending { if (it.featureVersion == 8) 100 else it.featureVersion }
            .firstOrNull()
    }

    private fun promptUserForCompatibleJdk(project: Project?, parentComponent: Component?): ResolvedJdk? {
        val chooseNow = MessageDialogBuilder.yesNo(
            "需要指定 JDK 8 / JDK 7 运行环境",
            "NC Home 的 SysConfig 工具依赖 JDK 8 或 JDK 7（不支持直接使用 JDK 17/21 启动）。\n未在当前项目 SDK 或 IDE 已注册的 JDK 中找到兼容版本，是否现在选择本地 JDK 8 目录？"
        ).yesText("选择 JDK 目录…").noText("取消").ask(parentComponent)
        if (!chooseNow) {
            return null
        }
        val descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor().apply {
            title = "选择用于运行 SysConfig 的 JDK 8 / JDK 7 目录"
            description = "请选择本地 JDK 8 或 JDK 7 安装主目录（例如 zulu-8.jdk/Contents/Home 或 jdk1.8.0_xxx）"
        }
        val chosen = FileChooser.chooseFile(descriptor, parentComponent, project, null) ?: return null
        val resolved = inspectJdkDirectory(chosen.path, "手动指定的 JDK", maxFeature = 11)
        if (resolved == null) {
            UapNotifications.error(
                project,
                "无效或不兼容的 JDK 目录",
                "所选目录不是可执行的 JDK 7 / JDK 8（或 JDK 11）：${chosen.path}"
            )
            return null
        }
        runCatching {
            PropertiesComponent.getInstance().setValue(SAVED_SYSCONFIG_JDK_KEY, resolved.homeDir.toString())
        }
        return resolved
    }
}
