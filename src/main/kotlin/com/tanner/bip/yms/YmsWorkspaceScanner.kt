package com.tanner.bip.yms

import org.w3c.dom.Document
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

object YmsWorkspaceScanner {

    data class YmsMicroserviceProject(
        val moduleName: String,
        val contextPath: String,
        val moduleDir: Path,
        val rootParentPomDir: Path
    )

    data class SecondPartyLibraryProject(
        val artifactId: String,
        val version: String,
        val moduleDir: Path
    )

    data class WorkspaceScanResult(
        val microservices: List<YmsMicroserviceProject>,
        val libraries: List<SecondPartyLibraryProject>
    )

    private val IGNORED_DIRS = setOf(
        ".git",
        ".idea",
        ".vscode",
        ".yoncode",
        "node_modules",
        "target",
        "build",
        "dist",
        "yms-home",
        "disks",
        "web-home"
    )

    @JvmStatic
    fun scan(workspaceRoot: Path, maxDepth: Int = 5): WorkspaceScanResult {
        if (!workspaceRoot.exists() || !workspaceRoot.isDirectory()) {
            return WorkspaceScanResult(emptyList(), emptyList())
        }
        val microservices = mutableListOf<YmsMicroserviceProject>()
        val libraries = mutableListOf<SecondPartyLibraryProject>()

        Files.walkFileTree(
            workspaceRoot,
            emptySet(),
            maxDepth,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (dir != workspaceRoot) {
                        val name = dir.fileName?.toString().orEmpty()
                        if (name.startsWith(".") || name in IGNORED_DIRS) {
                            return FileVisitResult.SKIP_SUBTREE
                        }
                    }
                    val pomFile = dir.resolve("pom.xml")
                    if (pomFile.isRegularFile()) {
                        inspectPomDirectory(workspaceRoot, dir, pomFile, microservices, libraries)
                    }
                    return FileVisitResult.CONTINUE
                }
            }
        )

        return WorkspaceScanResult(
            microservices = microservices.sortedBy { it.moduleName },
            libraries = libraries.sortedBy { it.artifactId }
        )
    }

    private fun inspectPomDirectory(
        workspaceRoot: Path,
        dir: Path,
        pomFile: Path,
        microservices: MutableList<YmsMicroserviceProject>,
        libraries: MutableList<SecondPartyLibraryProject>
    ) {
        val rawPom = runCatching { Files.readString(pomFile, StandardCharsets.UTF_8) }.getOrNull() ?: return
        val doc = parseXmlSafely(rawPom) ?: return
        val root = doc.documentElement ?: return

        val packaging = directChildText(root, "packaging").ifBlank { "jar" }
        if (packaging == "pom") {
            return
        }

        val artifactId = directChildText(root, "artifactId").ifBlank { dir.fileName?.toString().orEmpty() }
        val version = directChildText(root, "version").ifBlank {
            directParentChildText(root, "version").ifBlank { "1.0.0-SNAPSHOT" }
        }

        val moduleXmlCandidates = listOf(
            dir.resolve("src/main/resources/iuap-yms-module/module.xml"),
            dir.resolve("src/main/webapp/WEB-INF/classes/iuap-yms-module/module.xml")
        )
        val moduleXml = moduleXmlCandidates.firstOrNull { it.isRegularFile() }
        val isYmsMicroservice = moduleXml != null ||
            rawPom.contains("yms-module-maven-plugin") ||
            rawPom.contains("yms-module-simplify-maven-plugin")

        if (isYmsMicroservice) {
            val parsedModuleInfo = moduleXml?.let { parseModuleXmlFile(it) }
                ?: parseYmsPluginConfigurationFromPom(root)
            val fallbackName = extractBuildFinalName(root).ifBlank { artifactId.removeSuffix("-bootstrap") }
            val modName = parsedModuleInfo?.first?.takeIf { it.isNotBlank() } ?: fallbackName.ifBlank { artifactId }
            val ctxPath = parsedModuleInfo?.second?.takeIf { it.isNotBlank() } ?: "/$modName"
            val topParent = findTopmostPomParent(workspaceRoot, dir)
            microservices.add(
                YmsMicroserviceProject(
                    moduleName = modName,
                    contextPath = if (ctxPath.startsWith("/")) ctxPath else "/$ctxPath",
                    moduleDir = dir,
                    rootParentPomDir = topParent
                )
            )
        } else if (artifactId.isNotBlank()) {
            libraries.add(
                SecondPartyLibraryProject(
                    artifactId = artifactId,
                    version = version,
                    moduleDir = dir
                )
            )
        }
    }

    @JvmStatic
    fun parseModuleXmlFile(moduleXmlPath: Path): Pair<String, String>? {
        if (!moduleXmlPath.isRegularFile()) return null
        val content = runCatching { Files.readString(moduleXmlPath, StandardCharsets.UTF_8) }.getOrNull() ?: return null
        return parseModuleXmlString(content)
    }

    @JvmStatic
    fun parseModuleXmlString(xmlContent: String): Pair<String, String>? {
        val doc = parseXmlSafely(xmlContent) ?: return null
        val root = doc.documentElement ?: return null
        if (root.tagName != "module") return null
        val name = root.getAttribute("name")?.trim().orEmpty()
        if (name.isEmpty()) return null
        val rawCtx = root.getAttribute("context")?.trim().orEmpty().ifEmpty { "/$name" }
        val ctx = if (rawCtx.startsWith("/")) rawCtx else "/$rawCtx"
        return name to ctx
    }

    internal fun findTopmostPomParent(workspaceRoot: Path, moduleDir: Path): Path {
        var top = moduleDir
        var parent: Path? = top.parent
        while (parent != null && parent.startsWith(workspaceRoot) && parent.resolve("pom.xml").isRegularFile()) {
            top = parent
            parent = top.parent
        }
        return top
    }

    internal fun parseXmlSafely(xmlContent: String): Document? {
        return try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                isXIncludeAware = false
                isExpandEntityReferences = false
            }
            factory.newDocumentBuilder().parse(InputSource(StringReader(xmlContent)))
        } catch (_: Exception) {
            null
        }
    }

    @JvmStatic
    fun parseYmsPluginConfigurationFromPomXml(pomXmlContent: String): Pair<String, String>? {
        val doc = parseXmlSafely(pomXmlContent) ?: return null
        val root = doc.documentElement ?: return null
        return parseYmsPluginConfigurationFromPom(root)
    }

    internal fun parseYmsPluginConfigurationFromPom(root: org.w3c.dom.Element): Pair<String, String>? {
        val buildEl = directChildElement(root, "build") ?: return null
        val pluginsContainers = listOfNotNull(
            directChildElement(buildEl, "plugins"),
            directChildElement(buildEl, "pluginManagement")?.let { directChildElement(it, "plugins") }
        )
        for (pluginsEl in pluginsContainers) {
            val children = pluginsEl.childNodes
            for (i in 0 until children.length) {
                val pluginEl = children.item(i) as? org.w3c.dom.Element ?: continue
                if (pluginEl.tagName != "plugin") continue
                val pluginArtifactId = directChildText(pluginEl, "artifactId")
                if (pluginArtifactId != "yms-module-simplify-maven-plugin" &&
                    pluginArtifactId != "yms-module-maven-plugin"
                ) {
                    continue
                }
                val configEl = directChildElement(pluginEl, "configuration") ?: continue
                val modName = directChildText(configEl, "moduleName")
                val rawCtx = directChildText(configEl, "contextPath")
                if (modName.isNotEmpty() || rawCtx.isNotEmpty()) {
                    val effectiveName = modName.ifBlank { extractBuildFinalName(root) }
                    val effectiveCtx = when {
                        rawCtx.isNotEmpty() -> if (rawCtx.startsWith("/")) rawCtx else "/$rawCtx"
                        effectiveName.isNotEmpty() -> "/$effectiveName"
                        else -> "/"
                    }
                    if (effectiveName.isNotEmpty()) {
                        return effectiveName to effectiveCtx
                    }
                }
            }
        }
        return null
    }

    private fun extractBuildFinalName(root: org.w3c.dom.Element): String {
        val buildEl = directChildElement(root, "build") ?: return ""
        return directChildText(buildEl, "finalName")
    }

    private fun directChildElement(parent: org.w3c.dom.Element, tagName: String): org.w3c.dom.Element? {
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node is org.w3c.dom.Element && node.tagName == tagName) {
                return node
            }
        }
        return null
    }

    private fun directChildText(parent: org.w3c.dom.Element, tagName: String): String {
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node is org.w3c.dom.Element && node.tagName == tagName) {
                return node.textContent?.trim().orEmpty()
            }
        }
        return ""
    }

    private fun directParentChildText(root: org.w3c.dom.Element, tagName: String): String {
        val nodes = root.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node is org.w3c.dom.Element && node.tagName == "parent") {
                return directChildText(node, tagName)
            }
        }
        return ""
    }
}
