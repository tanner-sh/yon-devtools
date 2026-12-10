package com.tanner.bip.config

import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.projectRoots.JavaSdk
import com.intellij.openapi.projectRoots.ProjectJdkTable
import com.intellij.openapi.projectRoots.Sdk
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.roots.ui.configuration.ProjectStructureConfigurable
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.encoding.EncodingProjectManager
import com.tanner.bip.deps.BipMavenSettingsService
import com.tanner.ui.UapNotifications
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Properties
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * Keeps IDEA's per-project `Project SDK` as the single source of truth across editor indexing,
 * Maven sync, YMS run/debug configurations, and YPR disc packaging.
 *
 * When a YonBIP V5/V6 workspace (`yonbip-eco-parent >= 5.0` / `yms.version >= 25`) is opened with
 * a legacy JDK 8 Project SDK (inherited from global default for NC/UAP), prompts the user on EDT
 * to switch the current project's `Project SDK` to an installed JDK 21 (or JDK 17+) in one click.
 */
object BipProjectSdkHelper {

    private val ECO_PARENT_VER_REGEX = Regex(
        "<artifactId>\\s*yonbip-eco-parent\\s*</artifactId>\\s*<version>\\s*(\\d+)\\.",
        RegexOption.DOT_MATCHES_ALL
    )
    private val YMS_VER_PROP_REGEX = Regex("<yms\\.version>\\s*(\\d+)\\.")
    private val COMPILER_VER_REGEX = Regex("<(?:java\\.version|maven\\.compiler\\.release|maven\\.compiler\\.source)>\\s*(\\d+)")

    data class JdkCandidate(
        val existingSdk: Sdk?,
        val homePath: Path,
        val featureVersion: Int,
        val displayLabel: String
    )

    @JvmStatic
    fun getProjectSdkFeature(project: Project): Int? {
        val sdk = ProjectRootManager.getInstance(project).projectSdk ?: return null
        val javaSdk = runCatching { JavaSdk.getInstance() }.getOrNull()
        val fromVersion = javaSdk?.getVersion(sdk)?.maxLanguageLevel?.toJavaVersion()?.feature
        if (fromVersion != null) {
            return fromVersion
        }
        val home = sdk.homePath?.takeIf { it.isNotBlank() }?.let { Paths.get(it) } ?: return null
        return readJdkFeatureFromReleaseFile(home)
    }

    @JvmStatic
    fun detectProjectRequiresJdk17Plus(workspaceRoot: Path): Boolean {
        if (!workspaceRoot.exists() || !workspaceRoot.isDirectory()) return false

        val rootPoms = BipMavenSettingsService.discoverRootPomFiles(workspaceRoot)
        for (pom in rootPoms) {
            val content = runCatching { Files.readString(pom, StandardCharsets.UTF_8) }.getOrNull() ?: continue
            if (pomRequiresJdk17Plus(content)) {
                return true
            }
        }

        // Also check legacy/modern YPR standard.xml baseImage (e.g. java:jdk21-alpine)
        val stdXmlCandidates = mutableListOf(workspaceRoot.resolve("disk/setup/deploy/standard.xml"))
        val disksRoot = workspaceRoot.resolve("disks")
        if (disksRoot.isDirectory()) {
            runCatching {
                Files.list(disksRoot).use { dirs ->
                    dirs.filter { it.isDirectory() }.forEach { d ->
                        stdXmlCandidates.add(d.resolve("setup/deploy/standard.xml"))
                    }
                }
            }
        }
        for (stdXml in stdXmlCandidates) {
            if (!stdXml.isRegularFile()) continue
            val xml = runCatching { Files.readString(stdXml, StandardCharsets.UTF_8) }.getOrNull().orEmpty()
            if (xml.contains("jdk21", ignoreCase = true) || xml.contains("jdk17", ignoreCase = true)) {
                return true
            }
        }
        return false
    }

    @JvmName("pomRequiresJdk17Plus")
    internal fun pomRequiresJdk17Plus(pomContent: String): Boolean {
        ECO_PARENT_VER_REGEX.find(pomContent)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { major ->
            if (major >= 5) return true
        }
        YMS_VER_PROP_REGEX.find(pomContent)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { ymsMajor ->
            if (ymsMajor >= 25) return true
        }
        COMPILER_VER_REGEX.findAll(pomContent).forEach { match ->
            val ver = match.groupValues.getOrNull(1)?.toIntOrNull() ?: 0
            if (ver >= 17) return true
        }
        return false
    }

    /**
     * Checks whether the current project requires JDK 17/21 while its `Project SDK` is unset or `< 17`.
     * Prompts the user on EDT to switch the current project's `Project SDK` to an installed JDK 21 (or 17+),
     * continue with the existing SDK, or cancel.
     *
     * @return `false` only if the user explicitly clicked Cancel; `true` otherwise.
     */
    @JvmStatic
    fun ensureCompatibleProjectSdkOnEdt(project: Project): Boolean {
        val basePath = project.basePath ?: return true
        val workspaceRoot = Paths.get(basePath)
        if (!detectProjectRequiresJdk17Plus(workspaceRoot)) {
            return true
        }

        val currentSdk = ProjectRootManager.getInstance(project).projectSdk
        val currentFeature = getProjectSdkFeature(project)
        if (currentSdk != null && currentFeature != null && currentFeature >= 17) {
            return true
        }

        val currentLabel = if (currentSdk == null) {
            "未配置"
        } else {
            "${currentSdk.name} (Java ${currentFeature ?: "?"})"
        }

        val candidate = findBestJdk17PlusCandidate()
        if (candidate != null) {
            val choice = Messages.showYesNoCancelDialog(
                project,
                "检测到当前 YonBIP 旗舰版工程（V5 / V6）需要 JDK 17 / JDK 21，但当前项目的 Project SDK 为：$currentLabel。\n\n" +
                    "是否将当前项目的 Project SDK 切换为本机已安装的「${candidate.displayLabel}」？\n" +
                    "（仅修改当前项目配置，不影响其他 NC65 / NCC 项目的默认 JDK）",
                "项目 JDK 版本与旗舰版工程不匹配",
                "切换项目 SDK 为 JDK ${candidate.featureVersion}",
                "继续使用当前 SDK",
                "取消",
                Messages.getQuestionIcon()
            )
            return when (choice) {
                Messages.YES -> {
                    val applied = applyCandidateAsProjectSdk(project, candidate)
                    UapNotifications.info(
                        project,
                        "已切换当前项目 SDK 为 ${applied.name}",
                        "编辑器索引、Maven 构建、YMS 启动与 YPR 制盘已统一对齐至 ${applied.homePath}"
                    )
                    true
                }
                Messages.NO -> true
                else -> false
            }
        }

        val openSettingsChoice = Messages.showYesNoCancelDialog(
            project,
            "检测到当前 YonBIP 旗舰版工程（V5 / V6）需要 JDK 17 / JDK 21，但当前项目的 Project SDK 为：$currentLabel，且未在本机常见目录探测到 JDK 17+。\n\n" +
                "建议先在 Project Structure 中为当前项目配置 JDK 21。",
            "当前项目缺少 JDK 21",
            "打开 Project Structure…",
            "仍继续执行",
            "取消",
            Messages.getWarningIcon()
        )
        return when (openSettingsChoice) {
            Messages.YES -> {
                ShowSettingsUtil.getInstance().editConfigurable(
                    project,
                    ProjectStructureConfigurable.getInstance(project)
                )
                false
            }
            Messages.NO -> true
            else -> false
        }
    }

    internal fun findBestJdk17PlusCandidate(): JdkCandidate? {
        val javaSdkType = runCatching { JavaSdk.getInstance() }.getOrNull() ?: return null

        // 1. Prefer an existing registered SDK in IDEA's ProjectJdkTable
        val registeredSdks = runCatching {
            ProjectJdkTable.getInstance().getSdksOfType(javaSdkType)
        }.getOrDefault(emptyList())

        val registeredCandidates = registeredSdks.mapNotNull { sdk ->
            val home = sdk.homePath?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }?.takeIf { it.exists() }
                ?: return@mapNotNull null
            val feature = javaSdkType.getVersion(sdk)?.maxLanguageLevel?.toJavaVersion()?.feature
                ?: readJdkFeatureFromReleaseFile(home)
                ?: return@mapNotNull null
            if (feature >= 17) {
                JdkCandidate(sdk, home, feature, "${sdk.name} ($home)")
            } else {
                null
            }
        }
        if (registeredCandidates.isNotEmpty()) {
            return registeredCandidates.sortedWith(
                compareByDescending<JdkCandidate> { it.featureVersion == 21 }
                    .thenByDescending { it.featureVersion == 17 }
                    .thenByDescending { it.featureVersion }
            ).first()
        }

        // 2. Scan standard OS JVM directories and pick preferred JDK 21 / 17+
        val diskHomes = discoverSystemJdk17PlusHomes()
        val bestDisk = pickPreferredJdk17Plus(diskHomes) ?: return null
        val folderLabel = bestDisk.first.parent?.parent?.fileName?.toString()
            ?.takeIf { it.endsWith(".jdk") }
            ?: bestDisk.first.fileName?.toString().orEmpty()
        return JdkCandidate(
            existingSdk = null,
            homePath = bestDisk.first,
            featureVersion = bestDisk.second,
            displayLabel = "JDK ${bestDisk.second} ($folderLabel - ${bestDisk.first})"
        )
    }

    private fun applyCandidateAsProjectSdk(project: Project, candidate: JdkCandidate): Sdk {
        val javaSdkType = JavaSdk.getInstance()
        val homeStr = candidate.homePath.toAbsolutePath().toString()
        var targetSdk: Sdk? = candidate.existingSdk
        WriteAction.run<RuntimeException> {
            val jdkTable = ProjectJdkTable.getInstance()
            if (targetSdk == null) {
                targetSdk = jdkTable.getSdksOfType(javaSdkType).firstOrNull {
                    it.homePath?.let { p -> Paths.get(p).normalize() } == candidate.homePath.normalize()
                }
            }
            if (targetSdk == null) {
                val baseName = javaSdkType.suggestSdkName(null, homeStr)
                val existingNames = jdkTable.allJdks.map { it.name }.toSet()
                var uniqueName = baseName
                var seq = 2
                while (uniqueName in existingNames) {
                    uniqueName = "$baseName ($seq)"
                    seq++
                }
                val created = javaSdkType.createJdk(uniqueName, homeStr, false)
                jdkTable.addJdk(created)
                targetSdk = created
            }
            ProjectRootManager.getInstance(project).projectSdk = targetSdk
            runCatching {
                val encMgr = EncodingProjectManager.getInstance(project)
                if (!encMgr.defaultCharsetName.equals("UTF-8", ignoreCase = true)) {
                    encMgr.defaultCharsetName = "UTF-8"
                }
            }
        }
        return targetSdk!!
    }

    @JvmName("pickPreferredJdk17Plus")
    internal fun pickPreferredJdk17Plus(candidates: List<Pair<Path, Int>>): Pair<Path, Int>? {
        if (candidates.isEmpty()) return null
        return candidates.sortedWith(
            compareByDescending<Pair<Path, Int>> { it.second == 21 }
                .thenByDescending { it.second == 17 }
                .thenByDescending { it.second }
        ).first()
    }

    @JvmName("readJdkFeatureFromReleaseFile")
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

    @JvmName("parseJavaFeatureVersion")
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
}
