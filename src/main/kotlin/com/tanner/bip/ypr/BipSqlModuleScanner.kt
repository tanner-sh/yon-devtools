package com.tanner.bip.ypr

import com.intellij.openapi.util.JDOMUtil
import com.tanner.base.YonDevToolsPaths
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * Discovers YonBuilder engine SQL script modules (`<pkgCode>-scripts` / `<service_type>sql</service_type>`)
 * in the workspace, aligned with official YonCode (`yonbuilder-development-studio-explorer` `getScriptsServer`).
 */
object BipSqlModuleScanner {

    data class SqlScriptModule(
        val moduleCode: String,
        val description: String,
        val moduleDir: Path
    )

    private val IGNORED_SCAN_DIRS: Set<String> =
        YonDevToolsPaths.IGNORED_WORKSPACE_DIRS - YonDevToolsPaths.SCRIPTS_DIR_NAME

    @JvmStatic
    fun scanWorkspace(workspaceRoot: Path): List<SqlScriptModule> {
        if (!workspaceRoot.exists() || !workspaceRoot.isDirectory()) {
            return emptyList()
        }
        val normalizedRoot = workspaceRoot.toAbsolutePath().normalize()
        val byDir = LinkedHashMap<Path, SqlScriptModule>()

        Files.walkFileTree(normalizedRoot, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir != normalizedRoot) {
                    val name = dir.fileName?.toString().orEmpty()
                    if (name.startsWith(".") || name in IGNORED_SCAN_DIRS || name.startsWith("ybd-")) {
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    val depth = normalizedRoot.relativize(dir).nameCount
                    if (depth > 4) {
                        return FileVisitResult.SKIP_SUBTREE
                    }
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val fileName = file.fileName?.toString().orEmpty()
                if (fileName == "module.xml") {
                    val parentDir = file.parent?.toAbsolutePath()?.normalize() ?: return FileVisitResult.CONTINUE
                    if (parentDir != normalizedRoot && !containsBeOrFeSubdirs(parentDir)) {
                        parseSqlModuleXml(file)?.let { (code, desc) ->
                            val validXmlCode = code.takeIf { isValidSinglePathSegment(it) }.orEmpty()
                            val fallbackDirCode = parentDir.fileName?.toString().orEmpty()
                                .takeIf { isValidSinglePathSegment(it) }.orEmpty()
                            val effectiveCode = validXmlCode.ifBlank { fallbackDirCode }
                            if (effectiveCode.isNotEmpty()) {
                                byDir.putIfAbsent(parentDir, SqlScriptModule(effectiveCode, desc, parentDir))
                            }
                        }
                    }
                } else if (fileName.equals("DBDescribe.xml", ignoreCase = true)) {
                    findEnclosingDashScriptsDir(normalizedRoot, file)?.let { scriptsModDir ->
                        if (scriptsModDir !in byDir) {
                            val parsed = parseSqlModuleXml(scriptsModDir.resolve("module.xml"))
                            val fallbackName = scriptsModDir.fileName?.toString().orEmpty()
                                .takeIf { isValidSinglePathSegment(it) }.orEmpty()
                            val code = parsed?.first?.takeIf { isValidSinglePathSegment(it) } ?: fallbackName
                            if (code.isNotEmpty()) {
                                val desc = parsed?.second.orEmpty().ifBlank { code }
                                byDir[scriptsModDir] = SqlScriptModule(code, desc, scriptsModDir)
                            }
                        }
                    }
                }
                return FileVisitResult.CONTINUE
            }
        })

        val seenCodes = HashSet<String>()
        return byDir.values
            .sortedBy { it.moduleCode }
            .filter { seenCodes.add(it.moduleCode) }
    }

    @JvmStatic
    fun detectSqlModuleAt(dir: Path): SqlScriptModule? {
        if (!dir.exists() || !dir.isDirectory()) return null
        val normalized = dir.toAbsolutePath().normalize()
        val moduleXml = normalized.resolve("module.xml")
        parseSqlModuleXml(moduleXml)?.let { (code, desc) ->
            val validXmlCode = code.takeIf { isValidSinglePathSegment(it) }.orEmpty()
            if (code.isNotBlank() && validXmlCode.isEmpty()) {
                return null
            }
            val effectiveCode = validXmlCode.ifBlank {
                normalized.fileName?.toString().orEmpty().takeIf { isValidSinglePathSegment(it) }.orEmpty()
            }
            if (effectiveCode.isNotEmpty()) {
                return SqlScriptModule(effectiveCode, desc.ifBlank { effectiveCode }, normalized)
            }
        }
        val dirName = normalized.fileName?.toString().orEmpty()
        if (isValidSinglePathSegment(dirName) &&
            dirName.endsWith("-scripts", ignoreCase = true) &&
            (normalized.resolve("scripts/db/DBDescribe.xml").isRegularFile() ||
                normalized.resolve("db/DBDescribe.xml").isRegularFile())
        ) {
            return SqlScriptModule(dirName, dirName, normalized)
        }
        return null
    }

    @JvmStatic
    fun isSqlScriptModuleDirectory(dir: Path): Boolean =
        detectSqlModuleAt(dir) != null

    @JvmStatic
    fun isValidSinglePathSegment(raw: String?): Boolean {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") return false
        if (trimmed.contains('/') || trimmed.contains('\\') || trimmed.contains('\u0000')) return false
        if (trimmed.contains(':')) return false
        return runCatching {
            val path = Path.of(trimmed)
            !path.isAbsolute && path.nameCount == 1 && path.fileName?.toString() == trimmed
        }.getOrDefault(false)
    }

    @JvmStatic
    fun findInvalidSqlModuleNameAt(dir: Path): String? {
        if (!dir.exists() || !dir.isDirectory()) return null
        val moduleXml = dir.toAbsolutePath().normalize().resolve("module.xml")
        val parsed = parseSqlModuleXml(moduleXml) ?: return null
        val rawCode = parsed.first
        return if (rawCode.isNotBlank() && !isValidSinglePathSegment(rawCode)) rawCode else null
    }

    private fun parseSqlModuleXml(moduleXml: Path): Pair<String, String>? {
        if (!moduleXml.isRegularFile()) return null
        return try {
            val root = JDOMUtil.load(moduleXml)
            if (!root.name.equals("module", ignoreCase = true)) return null
            val serviceType = root.getChildTextTrim("service_type").orEmpty()
            if (!serviceType.equals("sql", ignoreCase = true)) return null
            val name = root.getAttributeValue("name")?.trim().orEmpty()
            val desc = root.getAttributeValue("description")?.trim().orEmpty()
            name to desc
        } catch (_: Exception) {
            null
        }
    }

    private fun findEnclosingDashScriptsDir(workspaceRoot: Path, dbDescribeFile: Path): Path? {
        var cur: Path? = dbDescribeFile.parent?.toAbsolutePath()?.normalize()
        while (cur != null && cur != workspaceRoot && cur.startsWith(workspaceRoot)) {
            val name = cur.fileName?.toString().orEmpty()
            if (name.endsWith("-scripts", ignoreCase = true)) {
                return cur
            }
            cur = cur.parent
        }
        return null
    }

    private fun containsBeOrFeSubdirs(dir: Path): Boolean {
        return runCatching {
            Files.list(dir).use { stream ->
                stream.anyMatch { child ->
                    val name = child.fileName?.toString().orEmpty()
                    child.isDirectory() && (name.endsWith("-be") || name.endsWith("-fe"))
                }
            }
        }.getOrDefault(false)
    }
}
