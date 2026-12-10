package com.tanner.bip.ypr

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.tanner.base.BusinessException
import com.tanner.bip.config.BipProjectSettings
import com.tanner.bip.deps.BipMavenRunner
import com.tanner.bip.deps.BipMavenSettingsService
import com.tanner.bip.deps.BipProcessConsoleRunner
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.isRegularFile

/**
 * Resolves `com.yonyou.iuap:iuap-ypr-ctl-v2` directly from the project's configured Yonyou Maven
 * Artifactory (or custom local JAR override) without bundling or extracting any SDK from YonCodeIDE.
 */
object YprCtlMavenResolver {

    const val GROUP_ID: String = "com.yonyou.iuap"
    const val ARTIFACT_ID: String = "iuap-ypr-ctl-v2"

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
    fun computeLocalRepoJarPath(localMavenRepo: Path, version: String): Path {
        val cleanVer = version.trim().ifEmpty { BipProjectSettings.DEFAULT_YPR_CTL_VERSION }
        return localMavenRepo
            .resolve("com/yonyou/iuap/$ARTIFACT_ID/$cleanVer/$ARTIFACT_ID-$cleanVer.jar")
            .normalize()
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
                throw BusinessException("配置的自定义 iuap-ypr-ctl JAR 文件不存在: $customPath")
            }
            return jar
        }

        val version = state.yprCtlVersion.trim().ifEmpty { BipProjectSettings.DEFAULT_YPR_CTL_VERSION }
        val localRepo = BipMavenRunner.resolveLocalMavenRepository(project)
        val expectedJar = computeLocalRepoJarPath(localRepo, version)
        if (expectedJar.isRegularFile()) {
            return expectedJar
        }

        indicator?.text = "正在从用友 Maven 私服按需拉取制盘内核 $ARTIFACT_ID:$version …"
        val settingsXml = BipMavenSettingsService.ensureAndBindProjectMavenSettings(project, overwriteExisting = false)
        val workDir = Paths.get(project.basePath ?: ".")
        val cmd = BipMavenRunner.buildMavenCommandLine(
            project = project,
            workingDirectory = workDir,
            arguments = listOf(
                "dependency:get",
                "-Dartifact=$GROUP_ID:$ARTIFACT_ID:$version:jar",
                "-Dtransitive=false"
            ),
            explicitSettingsXml = settingsXml
        )
        val output = BipProcessConsoleRunner.runCapturing(cmd, indicator, timeoutMs = 5 * 60 * 1000)
        if (output.exitCode != 0 || !expectedJar.isRegularFile()) {
            val tail = (output.stdoutLines + output.stderrLines).takeLast(20).joinToString("\n")
            throw BusinessException(
                "从 Maven 私服拉取 $GROUP_ID:$ARTIFACT_ID:$version 失败。若处于离线环境，可在旗舰版设置页手动指定本地 iuap-ypr-ctl JAR 路径。\n$tail"
            )
        }
        return expectedJar
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun buildCliArguments(request: YprCtlRequest): List<String> {
        val settingsPathStr = request.settingsXmlPath.toAbsolutePath().toString()
        val usage = request.patchUsage.trim().ifEmpty { "EMERGENCY" }
        return when (request.mode) {
            YprBuildMode.PRODUCT_DISC -> listOf(
                "product",
                "--setting-path",
                settingsPathStr
            )

            YprBuildMode.QP_PATCH -> {
                val modulesArg = requireModulesCsv(request.modules)
                val serial = YprProductYamlModel.normalizeBaselineSerialNum(
                    request.baselineProductSerialNum,
                    request.showVersion
                )
                if (serial.isEmpty()) {
                    throw BusinessException("构建紧急 / QP 补丁包时必须填写基线产品序列号 (baseline-product-serialNum)")
                }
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
        return GeneralCommandLine(javaBin.toAbsolutePath().toString())
            .withWorkDirectory(request.discDirectory.toFile())
            .withParameters(fullParams)
            .withEnvironment("JAVA_HOME", javaHome.toAbsolutePath().toString())
    }

    private fun requireModulesCsv(modules: List<String>): String {
        val clean = modules.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty()) {
            throw BusinessException("构建补丁包时请至少勾选一个要打包的模块 (--modules)")
        }
        return clean.joinToString(",")
    }
}
