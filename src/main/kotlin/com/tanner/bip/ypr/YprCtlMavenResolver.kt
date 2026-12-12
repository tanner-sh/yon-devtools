package com.tanner.bip.ypr

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.EnvironmentUtil
import com.tanner.base.BusinessException
import com.tanner.base.YonDevToolsPaths
import com.tanner.bip.config.BipProjectSettings
import com.tanner.bip.deps.BipMavenRunner
import com.tanner.bip.deps.BipMavenSettingsService
import com.tanner.bip.deps.BipProcessConsoleRunner
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
import java.util.Properties
import java.util.jar.JarFile
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * Resolves `com.yonyou.iuap:iuap-ypr-ctl-v2` (from project Artifactory or custom local JAR override).
 */
object YprCtlMavenResolver {

    const val GROUP_ID: String = "com.yonyou.iuap"
    const val ARTIFACT_ID_V2: String = "iuap-ypr-ctl-v2"
    const val ARTIFACT_ID: String = ARTIFACT_ID_V2
    private val LOG = Logger.getInstance(YprCtlMavenResolver::class.java)

    data class KernelCandidate(
        val artifactId: String,
        val version: String
    ) {
        val coordinates: String get() = "$GROUP_ID:$artifactId:$version"
    }

    enum class YprBuildMode(val displayLabel: String) {
        PRODUCT_DISC("完整旗舰版安装盘 (product)"),
        QP_PATCH("紧急 / QP 补丁包 (patch)"),
        APP_PATCH("基于 YPR 基线仓对比补丁 (app-patch)")
    }

    data class YprCtlRequest(
        val mode: YprBuildMode,
        val discDirectory: Path,
        val settingsXmlPath: Path,
        val modules: List<String> = emptyList(),
        val baselineProductSerialNum: String = "",
        val baselineVersion: String = "",
        val localYprRepoPath: Path? = null,
        val productCode: String = "",
        val productName: String = "",
        val patchUsage: String = "EMERGENCY",
        val showVersion: String = ""
    )

    @JvmStatic
    @JvmOverloads
    fun computeLocalRepoJarPath(
        localMavenRepo: Path,
        version: String,
        artifactId: String = ARTIFACT_ID_V2
    ): Path {
        val cleanVer = version.trim().ifEmpty { BipProjectSettings.DEFAULT_YPR_CTL_VERSION }
        return localMavenRepo
            .resolve("com/yonyou/iuap/$artifactId/$cleanVer/$artifactId-$cleanVer.jar")
            .normalize()
    }

    data class KernelJarInspection(
        val validV2Jar: Boolean,
        val artifactId: String = "",
        val version: String = "",
        val mainClass: String = "",
        val failureReason: String = ""
    )

    @JvmStatic
    fun inspectYprCtlJar(yprCtlJar: Path): KernelJarInspection {
        if (!yprCtlJar.isRegularFile()) {
            return KernelJarInspection(validV2Jar = false, failureReason = "JAR 文件不存在: $yprCtlJar")
        }
        return try {
            JarFile(yprCtlJar.toFile()).use { jf ->
                val manifest = jf.manifest
                val mainAttrs = manifest?.mainAttributes
                val mainClass = mainAttrs?.getValue("Main-Class")?.trim().orEmpty()
                val startClass = mainAttrs?.getValue("Start-Class")?.trim().orEmpty()
                val entryClass = startClass.ifEmpty { mainClass }
                if (entryClass.isEmpty()) {
                    return KernelJarInspection(
                        validV2Jar = false,
                        failureReason = "JAR 缺少可执行入口 (META-INF/MANIFEST.MF 未声明 Main-Class / Start-Class)"
                    )
                }

                val v1PomEntry = jf.getJarEntry("META-INF/maven/$GROUP_ID/iuap-ypr-ctl/pom.properties")
                if (v1PomEntry != null) {
                    return KernelJarInspection(
                        validV2Jar = false,
                        artifactId = "iuap-ypr-ctl",
                        mainClass = entryClass,
                        failureReason = "检测到已停止支持的旧版 v1 内核 (iuap-ypr-ctl)，请改用 iuap-ypr-ctl-v2"
                    )
                }

                val v2PomEntry = jf.getJarEntry("META-INF/maven/$GROUP_ID/$ARTIFACT_ID_V2/pom.properties")
                if (v2PomEntry != null) {
                    val props = Properties()
                    jf.getInputStream(v2PomEntry).use { props.load(it) }
                    val version = props.getProperty("version")?.trim().orEmpty()
                    return KernelJarInspection(
                        validV2Jar = true,
                        artifactId = ARTIFACT_ID_V2,
                        version = version,
                        mainClass = entryClass
                    )
                }

                val hasYprV2Marker = entryClass.contains("ypr", ignoreCase = true) ||
                    jf.entries().asSequence().any { e ->
                        val name = e.name
                        name.contains("ypr", ignoreCase = true) &&
                            (name.endsWith(".class") || name.endsWith("pom.properties"))
                    }
                if (!hasYprV2Marker) {
                    return KernelJarInspection(
                        validV2Jar = false,
                        mainClass = entryClass,
                        failureReason = "无法确认该 JAR 为有效的 iuap-ypr-ctl-v2 制盘内核（入口: $entryClass）"
                    )
                }
                val version = mainAttrs?.getValue("Implementation-Version")?.trim().orEmpty()
                KernelJarInspection(
                    validV2Jar = true,
                    artifactId = ARTIFACT_ID_V2,
                    version = version,
                    mainClass = entryClass
                )
            }
        } catch (e: Exception) {
            KernelJarInspection(
                validV2Jar = false,
                failureReason = "读取 JAR 归档失败: ${e.message ?: e.javaClass.simpleName}"
            )
        }
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun validateCustomYprCtlJar(yprCtlJar: Path): KernelJarInspection {
        val inspection = inspectYprCtlJar(yprCtlJar)
        if (!inspection.validV2Jar) {
            throw BusinessException(
                "自定义 YPR 制盘内核校验失败 (${yprCtlJar.toAbsolutePath().normalize()}): ${inspection.failureReason}"
            )
        }
        return inspection
    }

    @JvmStatic
    fun describeResolvedKernel(yprCtlJar: Path): String {
        val norm = yprCtlJar.toAbsolutePath().normalize()
        val fileName = norm.fileName?.toString().orEmpty()
        val inspection = inspectYprCtlJar(norm)
        val tag = when {
            inspection.validV2Jar && inspection.version.isNotBlank() -> "v2:${inspection.version}"
            inspection.validV2Jar -> "v2"
            else -> "unverified"
        }
        return "$tag [$fileName] ($norm)"
    }

    /**
     * Resolves the requested `iuap-ypr-ctl-v2` kernel version:
     * 1. Use local cache if the requested version is already cached.
     * 2. Otherwise attempt to download the requested version from Maven.
     */
    @JvmStatic
    @Throws(BusinessException::class)
    fun resolveYprCtlJarFromRepo(
        localRepo: Path,
        configuredVersion: String,
        downloader: (KernelCandidate, Path) -> Pair<Boolean, String>
    ): Path {
        val cleanVer = configuredVersion.trim().ifEmpty { BipProjectSettings.DEFAULT_YPR_CTL_VERSION }
        val primary = KernelCandidate(ARTIFACT_ID_V2, cleanVer)

        val primaryCached = computeLocalRepoJarPath(localRepo, primary.version, primary.artifactId)
        if (primaryCached.isRegularFile()) {
            val cachedInspection = inspectYprCtlJar(primaryCached)
            if (cachedInspection.validV2Jar) {
                LOG.info("Using cached YPR kernel ${primary.coordinates}: ${describeResolvedKernel(primaryCached)}")
                return primaryCached
            }
            LOG.warn(
                "Cached YPR kernel ${primary.coordinates} is invalid (${cachedInspection.failureReason}); " +
                    "deleting corrupted cache $primaryCached and re-downloading"
            )
            runCatching { Files.deleteIfExists(primaryCached) }
        }

        val (downloaded, tail) = downloader(primary, primaryCached)
        if (downloaded && primaryCached.isRegularFile()) {
            val downloadedInspection = inspectYprCtlJar(primaryCached)
            if (downloadedInspection.validV2Jar) {
                LOG.info("Downloaded YPR kernel ${primary.coordinates}: ${describeResolvedKernel(primaryCached)}")
                return primaryCached
            }
            runCatching { Files.deleteIfExists(primaryCached) }
            throw BusinessException(
                "拉取到的制盘内核 ${primary.coordinates} 校验失败（文件可能已损坏或被代理/认证页替换）：${downloadedInspection.failureReason}。" +
                    "\n已自动清理损坏缓存，请检查 Maven 私服配置与网络状态后重试，或在旗舰版设置页手动指定本地 iuap-ypr-ctl-v2 JAR 路径。"
            )
        }

        val tailBlock = if (tail.isNotBlank()) "\n$tail" else ""
        throw BusinessException(
            "解析指定制盘内核 ${primary.coordinates} 失败（本地未缓存且仓库拉取失败）。" +
                "\n若处于纯内网离线环境，可在旗舰版设置页手动指定本地 iuap-ypr-ctl-v2 JAR 路径。$tailBlock"
        )
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun resolveYprCtlJar(
        project: Project,
        indicator: ProgressIndicator? = null
    ): Path {
        val state = BipProjectSettings.getInstance(project).state
        val customPath = state.yprCtlCustomJarPath.trim()
        if (customPath.isNotEmpty()) {
            val jar = Paths.get(customPath)
            if (!jar.isRegularFile()) {
                throw BusinessException("配置的自定义 iuap-ypr-ctl-v2 JAR 文件不存在: $customPath")
            }
            validateCustomYprCtlJar(jar)
            LOG.info("Using custom YPR kernel: ${describeResolvedKernel(jar)}")
            return jar
        }

        val workDir = Paths.get(project.basePath ?: ".")
        val configuredVer = state.yprCtlVersion.trim().ifEmpty { BipProjectSettings.DEFAULT_YPR_CTL_VERSION }
        val localRepo = BipMavenRunner.resolveLocalMavenRepository(project)

        return resolveYprCtlJarFromRepo(localRepo, configuredVer) { candidate, expectedJar ->
            val settingsXml = BipMavenSettingsService.ensureAndBindProjectMavenSettings(project, overwriteExisting = false)
            indicator?.text = "正在从用友 Maven 仓库按需拉取制盘内核 ${candidate.artifactId}:${candidate.version} …"
            val args = listOf(
                "dependency:get",
                "-Dartifact=${candidate.coordinates}:jar",
                "-Dtransitive=false"
            )
            val cmd = BipMavenRunner.buildMavenCommandLine(
                project = project,
                workingDirectory = workDir,
                arguments = args,
                explicitSettingsXml = settingsXml
            )
            val output = BipProcessConsoleRunner.runCapturing(cmd, indicator, timeoutMs = 5 * 60 * 1000)
            val tail = (output.stdoutLines + output.stderrLines).takeLast(20).joinToString("\n")
            (output.exitCode == 0 && expectedJar.isRegularFile()) to tail
        }
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun buildCliArguments(request: YprCtlRequest): List<String> {
        val settingsPathStr = request.settingsXmlPath.toAbsolutePath().toString()
        val usage = request.patchUsage.trim().ifEmpty { "EMERGENCY" }
        return when (request.mode) {
            YprBuildMode.PRODUCT_DISC ->
                listOf("product", "--setting-path", settingsPathStr)

            YprBuildMode.QP_PATCH -> {
                val serial = YprProductYamlModel.normalizeBaselineSerialNum(
                    request.baselineProductSerialNum,
                    request.showVersion
                )
                if (serial.isEmpty()) {
                    throw BusinessException("构建紧急 / QP 补丁包时必须填写基线产品序列号 (baseline-product-serialNum)")
                }
                val modulesArg = requireModulesCsv(request.modules)
                listOf(
                    "patch",
                    "--modules",
                    modulesArg,
                    "--baseline-product-serialNum",
                    serial,
                    "--patchUsage",
                    usage,
                    "--setting-path",
                    settingsPathStr
                )
            }

            YprBuildMode.APP_PATCH -> {
                val modulesArg = requireModulesCsv(request.modules)
                val baselineVer = request.baselineVersion.trim()
                if (baselineVer.isEmpty()) {
                    throw BusinessException("构建基线仓对比补丁 (app-patch) 时必须填写基线版本号 (version)")
                }
                val yprRepo = request.localYprRepoPath
                    ?: throw BusinessException("构建基线仓对比补丁 (app-patch) 时必须指定本地 YPR 基线仓目录 (ypr-path)")
                buildList {
                    add("app-patch")
                    add("--modules")
                    add(modulesArg)
                    add("--version")
                    add(baselineVer)
                    add("--ypr-path")
                    add(yprRepo.toAbsolutePath().toString())
                    if (request.productCode.isNotBlank()) {
                        add("--product-code")
                        add(request.productCode.trim())
                    }
                    if (request.productName.isNotBlank()) {
                        add("--product-name")
                        add(request.productName.trim())
                    }
                    val normalizedSerial = YprProductYamlModel.normalizeBaselineSerialNum(
                        request.baselineProductSerialNum,
                        request.showVersion
                    )
                    if (normalizedSerial.isNotEmpty()) {
                        add("--baseline-serialNum")
                        add(normalizedSerial)
                    }
                    add("--patchUsage")
                    add(usage)
                    add("--setting-path")
                    add(settingsPathStr)
                }
            }
        }
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun buildJavaExecutionCommandLine(
        project: Project,
        yprCtlJar: Path,
        request: YprCtlRequest
    ): GeneralCommandLine {
        val javaHome = BipMavenRunner.resolveProjectJavaHome(project)
            ?: throw BusinessException("未找到可用的项目 JDK，请先在 Project Structure 中配置 JDK 21+")
        val javaExeName = if (SystemInfo.isWindows) "java.exe" else "java"
        val javaBin = javaHome.resolve("bin").resolve(javaExeName)
        if (!javaBin.isRegularFile()) {
            throw BusinessException("JDK 可执行文件不存在: $javaBin")
        }

        val cliArgs = buildCliArguments(request)
        val fullParams = buildList {
            add("-Dfile.encoding=UTF-8")
            add("-jar")
            add(yprCtlJar.toAbsolutePath().toString())
            addAll(cliArgs)
        }

        val workspaceRoot = YonDevToolsPaths.projectRoot(project) ?: request.discDirectory
        val shimDir = runCatching {
            val realMvn = BipMavenRunner.resolveMavenExecutable(project, request.discDirectory)
            ensureProjectMavenShim(workspaceRoot, realMvn, request.settingsXmlPath)
        }.getOrNull()

        val pathEntries = buildList {
            shimDir?.let { add(it.toAbsolutePath().toString()) }
            add(javaHome.resolve("bin").toAbsolutePath().toString())
            EnvironmentUtil.getValue("PATH")?.split(File.pathSeparator)?.filter { it.isNotBlank() }?.let { addAll(it) }
            System.getenv("PATH")?.split(File.pathSeparator)?.filter { it.isNotBlank() }?.let { addAll(it) }
            if (!SystemInfo.isWindows) {
                add("/opt/homebrew/bin")
                add("/usr/local/bin")
            }
        }.distinct()

        return GeneralCommandLine(javaBin.toAbsolutePath().toString())
            .withWorkDirectory(request.discDirectory.toFile())
            .withParameters(fullParams)
            .withEnvironment("JAVA_HOME", javaHome.toAbsolutePath().toString())
            .withEnvironment("PATH", pathEntries.joinToString(File.pathSeparator))
    }

    @JvmStatic
    fun ensureProjectMavenShim(workspaceRoot: Path, realMvnExecutable: Path, settingsXml: Path): Path {
        val shimDir = YonDevToolsPaths.ensureProjectBinShimDir(workspaceRoot)
        val realMvnStr = realMvnExecutable.toAbsolutePath().toString()
        val settingsStr = settingsXml.toAbsolutePath().toString()
        val trackingFlag = "-Daether.enhancedLocalRepository.trackingFilename=_disabled_"

        if (SystemInfo.isWindows) {
            val cmdShim = shimDir.resolve("mvn.cmd")
            val content = buildString {
                append("@echo off\r\n")
                append("\"$realMvnStr\" $trackingFlag -s \"$settingsStr\" %*\r\n")
                append("set YPR_MVN_RC=%ERRORLEVEL%\r\n")
                append("if exist \"output\" del /s /q \"output\\_disabled_\" >nul 2>&1\r\n")
                append("exit /b %YPR_MVN_RC%\r\n")
            }
            Files.writeString(cmdShim, content, StandardCharsets.UTF_8)
        } else {
            val shShim = shimDir.resolve("mvn")
            val content = buildString {
                append("#!/bin/sh\n")
                append("\"$realMvnStr\" $trackingFlag -s \"$settingsStr\" \"$@\"\n")
                append("rc=\$?\n")
                append("for arg in \"\$@\"; do\n")
                append("  case \"\$arg\" in\n")
                append("    -DoutputDirectory=*)\n")
                append("      outDir=\"\${arg#-DoutputDirectory=}\"\n")
                append("      if [ -n \"\$outDir\" ] && [ -d \"\$outDir\" ]; then\n")
                append("        find \"\$outDir\" -name '_disabled_' -type f -delete 2>/dev/null || true\n")
                append("      fi\n")
                append("      ;;\n")
                append("  esac\n")
                append("done\n")
                append("exit \$rc\n")
            }
            Files.writeString(shShim, content, StandardCharsets.UTF_8)
            runCatching {
                val perms = Files.getPosixFilePermissions(shShim).toMutableSet()
                perms.add(PosixFilePermission.OWNER_EXECUTE)
                perms.add(PosixFilePermission.GROUP_EXECUTE)
                perms.add(PosixFilePermission.OTHERS_EXECUTE)
                Files.setPosixFilePermissions(shShim, perms)
            }
        }
        return shimDir
    }

    data class OutputArchiveSnapshot(
        val files: Map<Path, Pair<Long, Long>>
    )

    data class YprBuildVerification(
        val success: Boolean,
        val producedArchives: List<Path>,
        val failureReason: String = ""
    )

    @JvmStatic
    fun snapshotOutputArchives(outputDirectory: Path): OutputArchiveSnapshot {
        val normalizedOut = outputDirectory.toAbsolutePath().normalize()
        if (!normalizedOut.exists() || !normalizedOut.isDirectory()) {
            return OutputArchiveSnapshot(emptyMap())
        }
        val records = LinkedHashMap<Path, Pair<Long, Long>>()
        runCatching {
            Files.walk(normalizedOut, 4).use { stream ->
                stream.filter { it.isRegularFile() && it.fileName.toString().endsWith(".tar.gz") }
                    .forEach { file ->
                        val norm = file.toAbsolutePath().normalize()
                        val size = runCatching { Files.size(norm) }.getOrDefault(0L)
                        val mtime = runCatching { Files.getLastModifiedTime(norm).toMillis() }.getOrDefault(0L)
                        records[norm] = size to mtime
                    }
            }
        }
        return OutputArchiveSnapshot(records)
    }

    /**
     * Verifies process termination status, JVM exit code, AND that `iuap-ypr-ctl-v2` actually produced at least one
     * new or updated non-empty `.tar.gz` archive under [outputDirectory].
     *
     * Necessary because:
     * 1. Some CLI command failures can still exit with status code `0` without writing a valid archive.
     * 2. User stop or console detach (`OSProcessHandler.detachProcess()`, which fires `exitCode = 0`) can leave an
     *    in-flight archive partially written in staging and must NEVER be published.
     */
    @JvmStatic
    @JvmOverloads
    fun verifyBuildOutcome(
        exitCode: Int,
        outputDirectory: Path,
        beforeSnapshot: OutputArchiveSnapshot,
        terminationKind: com.tanner.bip.deps.BipProcessConsoleRunner.TerminationKind =
            com.tanner.bip.deps.BipProcessConsoleRunner.TerminationKind.NORMAL
    ): YprBuildVerification {
        when (terminationKind) {
            com.tanner.bip.deps.BipProcessConsoleRunner.TerminationKind.STOPPED -> {
                return YprBuildVerification(
                    success = false,
                    producedArchives = emptyList(),
                    failureReason = "制盘进程已被手动停止，已跳过归档产物发布"
                )
            }
            com.tanner.bip.deps.BipProcessConsoleRunner.TerminationKind.DETACHED -> {
                return YprBuildVerification(
                    success = false,
                    producedArchives = emptyList(),
                    failureReason = "制盘进程已从控制台分离，无法确认归档完整性，已跳过产物发布"
                )
            }
            com.tanner.bip.deps.BipProcessConsoleRunner.TerminationKind.NORMAL -> Unit
        }
        if (exitCode != 0) {
            return YprBuildVerification(
                success = false,
                producedArchives = emptyList(),
                failureReason = "制盘进程退出码异常 (exit=$exitCode)，请查看底部 Run 控制台日志排查详细原因"
            )
        }
        val afterSnapshot = snapshotOutputArchives(outputDirectory)
        val produced = afterSnapshot.files.entries
            .filter { (path, meta) ->
                val (size, mtime) = meta
                if (size <= 0L) {
                    false
                } else {
                    val prev = beforeSnapshot.files[path]
                    prev == null || prev.first != size || prev.second != mtime
                }
            }
            .sortedByDescending { it.value.second }
            .map { it.key }

        if (produced.isEmpty()) {
            return YprBuildVerification(
                success = false,
                producedArchives = emptyList(),
                failureReason = "制盘内核执行期间发生异常中断，未在 output/ 下生成新的 .tar.gz 安装包（常见原因：补丁模块与基线无差异、基线序列号不存在或配置项缺失），请查看底部 Run 控制台错误堆栈"
            )
        }
        return YprBuildVerification(
            success = true,
            producedArchives = produced
        )
    }

    private fun requireModulesCsv(modules: List<String>): String {
        val clean = modules.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty()) {
            throw BusinessException("构建补丁包时请至少勾选一个要打包的模块 (--modules)")
        }
        return clean.joinToString(",")
    }
}
