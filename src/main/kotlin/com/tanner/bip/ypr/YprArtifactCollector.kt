package com.tanner.bip.ypr

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.tanner.base.BusinessException
import com.tanner.bip.config.BipProjectSettings
import com.tanner.bip.deps.BipFrontendDepsService
import com.tanner.bip.deps.BipFrontendProjectScanner
import com.tanner.bip.deps.BipMavenRunner
import com.tanner.bip.deps.BipMavenSettingsService
import com.tanner.bip.deps.BipProcessConsoleRunner
import com.tanner.bip.yms.YmsWorkspaceScanner
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * Stages backend `*-module.war`, database `scripts/db/`, and frontend `<appCode>.zip` bundles
 * into `disks/<discName>/package/` and `disks/<discName>/scripts/`, then strips `.DS_Store` artifacts.
 */
object YprArtifactCollector {

    @JvmStatic
    @Throws(BusinessException::class)
    fun stageSelectedArtifacts(
        project: Project,
        discDirectory: Path,
        backendModules: List<YmsWorkspaceScanner.YmsMicroserviceProject>,
        frontendProjects: List<BipFrontendProjectScanner.FeProjectInfo>,
        workspaceRoot: Path,
        indicator: ProgressIndicator? = null
    ) {
        Files.createDirectories(discDirectory.resolve("package"))
        Files.createDirectories(discDirectory.resolve("scripts"))

        if (backendModules.isNotEmpty()) {
            stageBackendModules(project, backendModules, discDirectory, indicator)
        }
        if (frontendProjects.isNotEmpty()) {
            stageFrontendProjects(project, frontendProjects, discDirectory, indicator)
        }

        // Sync root/module database scripts if present
        val scriptCandidates = linkedSetOf<Path>()
        scriptCandidates.add(workspaceRoot.resolve("scripts/db"))
        backendModules.forEach {
            scriptCandidates.add(it.rootParentPomDir.resolve("scripts/db"))
            scriptCandidates.add(it.moduleDir.resolve("scripts/db"))
        }
        for (dbDir in scriptCandidates) {
            if (dbDir.isDirectory()) {
                syncDatabaseScripts(dbDir, discDirectory.resolve("scripts"))
            }
        }

        purgeDsStoreFiles(discDirectory.resolve("package"))
        purgeDsStoreFiles(discDirectory.resolve("scripts"))
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun stageBackendModules(
        project: Project,
        backendModules: List<YmsWorkspaceScanner.YmsMicroserviceProject>,
        discDirectory: Path,
        indicator: ProgressIndicator? = null
    ) {
        val settingsXml = BipMavenSettingsService.ensureAndBindProjectMavenSettings(project, overwriteExisting = false)
        val ymsVersion = BipProjectSettings.getInstance(project).state.ymsVersion.trim()

        val parentRoots = backendModules
            .map { it.rootParentPomDir }
            .distinct()
            .filter { parent -> backendModules.any { it.moduleDir != parent && it.rootParentPomDir == parent } }

        for (parentDir in parentRoots) {
            indicator?.text = "正在编译后端父工程依赖 (${parentDir.fileName})…"
            val installCmd = BipMavenRunner.buildMavenCommandLine(
                project = project,
                workingDirectory = parentDir,
                arguments = listOf("-Dmaven.test.skip=true", "install"),
                explicitSettingsXml = settingsXml
            )
            runProcessOrThrow("编译后端父工程 ${parentDir.fileName}", installCmd, indicator)
        }

        for ((index, ms) in backendModules.withIndex()) {
            indicator?.text = "正在构建后端制盘产物 (${index + 1}/${backendModules.size}): ${ms.moduleName}…"
            val buildArgs = buildList {
                add("-U")
                add("-Dmaven.test.skip=true")
                add("-Dyms.generateConfigFiles=true")
                if (ymsVersion.isNotEmpty()) {
                    add("-Dyms.ymsHomeVersion=$ymsVersion")
                }
                add("package")
                add("yms-module:build")
            }
            val moduleCmd = BipMavenRunner.buildMavenCommandLine(
                project = project,
                workingDirectory = ms.moduleDir,
                arguments = buildArgs,
                explicitSettingsXml = settingsXml
            )
            runProcessOrThrow("打包后端模块 ${ms.moduleName}", moduleCmd, indicator)

            val warFile = findBuiltModuleWar(ms.moduleDir, ms.moduleName)
                ?: throw BusinessException("模块 ${ms.moduleName} 构建完成但未在 target/ 下找到 *-module.war 产物")
            stageBackendWarFile(discDirectory, warFile)
        }
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun stageFrontendProjects(
        project: Project,
        frontendProjects: List<BipFrontendProjectScanner.FeProjectInfo>,
        discDirectory: Path,
        indicator: ProgressIndicator? = null
    ) {
        val registryUrl = BipProjectSettings.getInstance(project).state.npmRegistryUrl
        for ((index, fe) in frontendProjects.withIndex()) {
            indicator?.text = "正在构建前端工程 (${index + 1}/${frontendProjects.size}): ${fe.name}…"
            BipFrontendDepsService.upsertProjectNpmrc(fe.directory, registryUrl)

            val buildCmd = when {
                "build" in fe.scripts -> BipFrontendDepsService.buildNpmScriptCommandLine(fe.directory, "build")
                fe.directory.resolve("build.js").isRegularFile() -> buildNodeBuildJsCommandLine(fe.directory)
                else -> throw BusinessException("前端工程 ${fe.name} 未定义 npm build 脚本且不存在 build.js")
            }
            runProcessOrThrow("构建前端工程 ${fe.name}", buildCmd, indicator)
            packageFrontendBuildOutput(fe.directory, fe.domainKey.ifBlank { fe.name }, discDirectory)
        }
    }

    @JvmStatic
    fun stageBackendWarFile(discDirectory: Path, warFile: Path): Path {
        val fileName = warFile.fileName.toString()
        val moduleCode = fileName.removeSuffix("-module.war").removeSuffix(".war")
        val targetDir = discDirectory.resolve("package").resolve(moduleCode)
        Files.createDirectories(targetDir)
        val targetWar = targetDir.resolve(fileName)
        Files.copy(warFile, targetWar, StandardCopyOption.REPLACE_EXISTING)
        return targetWar
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun packageFrontendBuildOutput(
        feDirectory: Path,
        appCode: String,
        discDirectory: Path
    ): Path {
        val cleanCode = appCode.trim()
        if (cleanCode.isEmpty()) {
            throw BusinessException("前端应用编码不能为空")
        }
        val outputBuildDir = locateFrontendDistDir(feDirectory, cleanCode)
            ?: throw BusinessException("未在前端工程 $feDirectory 下找到构建输出目录 (dist / build / yonyoucloud-buildproduct)")

        val targetAppDir = discDirectory.resolve("package").resolve(cleanCode)
        Files.createDirectories(targetAppDir)
        val zipPath = targetAppDir.resolve("$cleanCode.zip")

        ZipOutputStream(Files.newOutputStream(zipPath), StandardCharsets.UTF_8).use { zos ->
            val addedEntries = HashSet<String>()

            // 1. Add built static assets
            Files.walkFileTree(outputBuildDir, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (file.fileName?.toString() == ".DS_Store") {
                        return FileVisitResult.CONTINUE
                    }
                    val rel = outputBuildDir.relativize(file).toString().replace('\\', '/')
                    if (rel.isNotEmpty() && addedEntries.add(rel)) {
                        zos.putNextEntry(ZipEntry(rel))
                        Files.copy(file, zos)
                        zos.closeEntry()
                    }
                    return FileVisitResult.CONTINUE
                }
            })

            // 2. Ensure package.json at root if not already inside outputBuildDir
            val pkgJson = feDirectory.resolve("package.json")
            if (pkgJson.isRegularFile() && addedEntries.add("package.json")) {
                zos.putNextEntry(ZipEntry("package.json"))
                Files.copy(pkgJson, zos)
                zos.closeEntry()
            }

            // 3. Ensure module.xml at root
            val existingModuleXml = listOf(
                outputBuildDir.resolve("module.xml"),
                feDirectory.resolve("module.xml"),
                feDirectory.resolve("yonyoucloud-buildproduct/module.xml")
            ).firstOrNull { it.isRegularFile() }

            if (addedEntries.add("module.xml")) {
                zos.putNextEntry(ZipEntry("module.xml"))
                if (existingModuleXml != null) {
                    Files.copy(existingModuleXml, zos)
                } else {
                    val syntheticXml = """<?xml version="1.0" encoding="UTF-8"?>
<module name="$cleanCode" context="/$cleanCode" type="fe"/>
"""
                    zos.write(syntheticXml.toByteArray(StandardCharsets.UTF_8))
                }
                zos.closeEntry()
            }
        }
        return zipPath
    }

    @JvmStatic
    fun syncDatabaseScripts(sourceDbDir: Path, targetScriptsDir: Path): Int {
        if (!sourceDbDir.exists() || !sourceDbDir.isDirectory()) {
            return 0
        }
        var copied = 0
        Files.walkFileTree(sourceDbDir, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (file.fileName?.toString() == ".DS_Store") {
                    return FileVisitResult.CONTINUE
                }
                val rel = sourceDbDir.relativize(file)
                val dest = targetScriptsDir.resolve(rel)
                Files.createDirectories(dest.parent)
                Files.copy(file, dest, StandardCopyOption.REPLACE_EXISTING)
                copied++
                return FileVisitResult.CONTINUE
            }
        })
        return copied
    }

    @JvmStatic
    fun purgeDsStoreFiles(rootDirectory: Path): Int {
        if (!rootDirectory.exists() || !rootDirectory.isDirectory()) {
            return 0
        }
        var deleted = 0
        Files.walkFileTree(rootDirectory, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (file.fileName?.toString() == ".DS_Store") {
                    if (Files.deleteIfExists(file)) {
                        deleted++
                    }
                }
                return FileVisitResult.CONTINUE
            }
        })
        return deleted
    }

    internal fun findBuiltModuleWar(moduleDir: Path, preferredModuleName: String): Path? {
        val targetDir = moduleDir.resolve("target")
        if (!targetDir.isDirectory()) return null
        val exact = targetDir.resolve("$preferredModuleName-module.war")
        if (exact.isRegularFile()) return exact
        return Files.list(targetDir).use { stream ->
            stream.filter { it.isRegularFile() && it.fileName.toString().endsWith("-module.war") }
                .findFirst()
                .orElse(null)
        }
    }

    private fun locateFrontendDistDir(feDir: Path, appCode: String): Path? {
        val candidates = listOf(
            feDir.resolve("yonyoucloud-buildproduct").resolve(appCode),
            feDir.resolve("yonyoucloud-buildproduct"),
            feDir.resolve("dist"),
            feDir.resolve("build")
        )
        return candidates.firstOrNull { it.isDirectory() && hasAnyRegularFile(it) }
    }

    private fun hasAnyRegularFile(dir: Path): Boolean {
        return runCatching {
            Files.walk(dir).use { stream -> stream.anyMatch { it.isRegularFile() } }
        }.getOrDefault(false)
    }

    private fun buildNodeBuildJsCommandLine(feDir: Path): GeneralCommandLine {
        val nodeExe = BipFrontendDepsService.resolveNodeExecutable()
        val binDir = nodeExe.parent?.toAbsolutePath()?.toString().orEmpty()
        val existingPath = System.getenv("PATH").orEmpty()
        val mergedPath = if (binDir.isNotEmpty()) "$binDir${File.pathSeparator}$existingPath" else existingPath
        return GeneralCommandLine(nodeExe.toAbsolutePath().toString())
            .withWorkDirectory(feDir.toFile())
            .withParameters("build.js")
            .withEnvironment("PATH", mergedPath)
            .withEnvironment("NODE_TLS_REJECT_UNAUTHORIZED", "0")
    }

    private fun runProcessOrThrow(
        stepTitle: String,
        commandLine: GeneralCommandLine,
        indicator: ProgressIndicator?
    ) {
        val out = BipProcessConsoleRunner.runCapturing(commandLine, indicator, timeoutMs = 20 * 60 * 1000)
        if (out.exitCode != 0) {
            val tail = (out.stdoutLines + out.stderrLines).takeLast(25).joinToString("\n")
            throw BusinessException("$stepTitle 失败 (exit=${out.exitCode}):\n$tail")
        }
    }
}
