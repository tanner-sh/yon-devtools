package com.tanner.bip.deps

import com.google.gson.JsonParser
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

object BipFrontendProjectScanner {

    enum class FeFramework {
        MDF,
        TNE,
        YNF,
        WEB
    }

    data class FeProjectInfo(
        val name: String,
        val domainKey: String,
        val directory: Path,
        val framework: FeFramework,
        val scripts: Set<String>
    ) {
        fun displayLabel(workspaceRoot: Path): String {
            val rel = runCatching { workspaceRoot.relativize(directory).toString() }
                .getOrDefault(directory.fileName?.toString().orEmpty())
                .ifEmpty { "." }
            return "$name [${framework.name}] ($rel)"
        }
    }

    private val IGNORED_DIRS = setOf(
        "node_modules",
        ".git",
        ".idea",
        ".vscode",
        ".yoncode",
        "dist",
        "build",
        "target",
        "yms-home",
        "web-home",
        "disks",
        "yonyoucloud-buildproduct",
        "NGINX_OSS"
    )

    @JvmStatic
    fun scanWorkspace(workspaceRoot: Path, maxDepth: Int = 4): List<FeProjectInfo> {
        if (!workspaceRoot.exists() || !workspaceRoot.isDirectory()) {
            return emptyList()
        }
        val found = mutableListOf<FeProjectInfo>()
        Files.walkFileTree(
            workspaceRoot,
            emptySet(),
            maxDepth,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (dir != workspaceRoot) {
                        val folderName = dir.fileName?.toString().orEmpty()
                        if (folderName.startsWith(".") || folderName in IGNORED_DIRS) {
                            return FileVisitResult.SKIP_SUBTREE
                        }
                    }
                    val pkgJson = dir.resolve("package.json")
                    if (pkgJson.isRegularFile()) {
                        parseFeProject(dir, pkgJson)?.let { found.add(it) }
                    }
                    return FileVisitResult.CONTINUE
                }
            }
        )
        return found.sortedBy { it.directory.toString() }
    }

    private fun parseFeProject(dir: Path, pkgJson: Path): FeProjectInfo? {
        return try {
            val raw = Files.readString(pkgJson, StandardCharsets.UTF_8)
            val obj = JsonParser.parseString(raw).asJsonObject
            val name = obj.get("name")?.asString?.takeIf { it.isNotBlank() }
                ?: dir.fileName?.toString().orEmpty()
            val domainKey = obj.get("domainKey")?.asString?.takeIf { it.isNotBlank() }
                ?: name.removeSuffix("-fe")
            val scriptsObj = obj.getAsJsonObject("scripts")
            val scripts = scriptsObj?.keySet()?.toSet() ?: emptySet()

            val depsText = buildString {
                obj.getAsJsonObject("dependencies")?.let { append(it.toString()) }
                obj.getAsJsonObject("devDependencies")?.let { append(it.toString()) }
            }

            val framework = when {
                dir.resolve("build.js").isRegularFile() ||
                    dir.resolve("src/business").isDirectory() ||
                    depsText.contains("@mdf/") -> FeFramework.MDF
                dir.fileName?.toString()?.endsWith("-tne") == true ||
                    dir.resolve("apps").isDirectory() -> FeFramework.TNE
                depsText.contains("ynf") || obj.has("ynf") -> FeFramework.YNF
                else -> FeFramework.WEB
            }

            FeProjectInfo(
                name = name,
                domainKey = domainKey,
                directory = dir,
                framework = framework,
                scripts = scripts
            )
        } catch (_: Exception) {
            null
        }
    }
}
