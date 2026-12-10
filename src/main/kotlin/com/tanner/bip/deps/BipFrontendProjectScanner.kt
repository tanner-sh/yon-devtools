package com.tanner.bip.deps

import com.google.gson.JsonParser
import org.xml.sax.InputSource
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import javax.xml.parsers.DocumentBuilderFactory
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
        val scripts: Set<String>,
        val moduleCode: String = name
    ) {
        fun displayLabel(workspaceRoot: Path): String {
            val rel = runCatching { workspaceRoot.relativize(directory).toString() }
                .getOrDefault(directory.fileName?.toString().orEmpty())
                .ifEmpty { "." }
            val labelName = moduleCode.ifBlank { name }
            return "$labelName [${framework.name}] ($rel)"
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
            val dirName = dir.fileName?.toString().orEmpty()
            val name = obj.get("name")?.asString?.takeIf { it.isNotBlank() }
                ?: dirName
            val domainKey = obj.get("domainKey")?.asString?.takeIf { it.isNotBlank() }
                ?: name.removeSuffix("-fe")
            val scriptsObj = obj.getAsJsonObject("scripts")
            val scripts = scriptsObj?.keySet()
                ?.filter { !it.startsWith("_") }
                ?.toSet() ?: emptySet()

            val moduleXmlInfo = parseFrontendModuleXml(dir.resolve("module.xml"))
            val moduleCode = moduleXmlInfo?.first?.takeIf { it.isNotBlank() }
                ?: dirName.takeIf { it.endsWith("-fe") || it.startsWith("ynf-") }
                ?: name
            val nginxMode = moduleXmlInfo?.second?.lowercase().orEmpty()

            val depsText = buildString {
                obj.getAsJsonObject("dependencies")?.let { append(it.toString()) }
                obj.getAsJsonObject("devDependencies")?.let { append(it.toString()) }
            }

            val framework = when {
                nginxMode == "mdf" ||
                    dir.resolve("build.js").isRegularFile() ||
                    dir.resolve("src/business").isDirectory() ||
                    depsText.contains("@mdf/") -> FeFramework.MDF
                nginxMode.startsWith("tne") ||
                    dirName.endsWith("-tne") ||
                    dir.resolve("apps").isDirectory() -> FeFramework.TNE
                depsText.contains("yds-scripts") ||
                    depsText.contains("ynf") ||
                    obj.has("ynf") ||
                    dirName.startsWith("ynf-") ||
                    nginxMode == "ucf" -> FeFramework.YNF
                else -> FeFramework.WEB
            }

            FeProjectInfo(
                name = name,
                domainKey = domainKey,
                directory = dir,
                framework = framework,
                scripts = scripts,
                moduleCode = moduleCode
            )
        } catch (_: Exception) {
            null
        }
    }

    @JvmStatic
    fun parseFrontendModuleXml(moduleXmlPath: Path): Pair<String, String>? {
        if (!moduleXmlPath.isRegularFile()) return null
        return try {
            val content = Files.readString(moduleXmlPath, StandardCharsets.UTF_8)
            val factory = DocumentBuilderFactory.newInstance().apply {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                isXIncludeAware = false
                isExpandEntityReferences = false
            }
            val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(content)))
            val root = doc.documentElement ?: return null
            if (root.tagName != "module") return null
            val modName = root.getAttribute("name")?.trim().orEmpty()
            var nginxMode = ""
            val children = root.childNodes
            for (i in 0 until children.length) {
                val child = children.item(i)
                if (child is org.w3c.dom.Element && child.tagName == "nginx_mode") {
                    nginxMode = child.textContent?.trim().orEmpty()
                    break
                }
            }
            if (modName.isEmpty() && nginxMode.isEmpty()) null else (modName to nginxMode)
        } catch (_: Exception) {
            null
        }
    }
}
