package com.tanner.actionsearch

import com.intellij.ide.util.gotoByName.ChooseByNameItemProvider
import com.intellij.ide.util.gotoByName.ChooseByNameViewModel
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.util.Processor
import com.intellij.util.containers.ContainerUtil
import com.tanner.actionsearch.entity.Action
import com.tanner.base.UapHomeProfileDetector
import com.tanner.base.UapProjectEnvironment
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Collections
import java.util.jar.JarFile

class MyChooseByNameItemProvider : ChooseByNameItemProvider {

    override fun filterNames(
        base: ChooseByNameViewModel,
        names: Array<String>,
        pattern: String
    ): List<String> {
        return ArrayList()
    }

    override fun filterElements(
        base: ChooseByNameViewModel,
        pattern: String,
        everywhere: Boolean,
        cancelled: ProgressIndicator,
        consumer: Processor<Any>
    ): Boolean {
        val normalizedPattern = pattern.lowercase()
        val allItems = loadAllNccActionItems(base.project, cancelled)
        val matched = allItems.filter { item -> matches(item, normalizedPattern) }
        cancelled.checkCanceled()
        return ContainerUtil.process(matched, consumer)
    }

    companion object {

        private val SKIPPED_PROJECT_DIRS = setOf(
            ".git", ".idea", ".gradle", "build", "target", "out", "node_modules"
        )

        @Volatile
        private var sharedCache: ActionIndexCache? = null

        @JvmStatic
        fun matches(item: NccActionItem, normalizedPattern: String): Boolean {
            if (normalizedPattern.isEmpty()) {
                return true
            }
            return containsIgnoreCase(item.name, normalizedPattern) ||
                containsIgnoreCase(item.label, normalizedPattern) ||
                containsIgnoreCase(item.clazz, normalizedPattern)
        }

        private fun containsIgnoreCase(value: String?, normalizedPattern: String): Boolean {
            return value != null && value.lowercase().contains(normalizedPattern)
        }

        @JvmStatic
        fun loadAllNccActionItems(project: Project?, indicator: ProgressIndicator?): List<NccActionItem> {
            if (project == null || project.isDisposed) {
                return emptyList()
            }
            val instance = UapProjectEnvironment.getInstance(project) ?: return emptyList()
            return loadAllNccActionItemsFromHome(
                uapHomePath = instance.uapHomePath,
                activeWebApp = instance.activeWebApp,
                projectBasePath = project.basePath,
                indicator = indicator
            )
        }

        @JvmStatic
        fun loadAllNccActionItemsFromHome(uapHomePath: String?, indicator: ProgressIndicator?): List<NccActionItem> {
            return loadAllNccActionItemsFromHome(
                uapHomePath = uapHomePath,
                activeWebApp = null,
                projectBasePath = null,
                indicator = indicator
            )
        }

        /**
         * Strictly read-only multi-source Action index:
         * 1. JARs inside `WEB-INF/lib` containing `yyconfig/modules/.../action/...xml` (zero-mutation unmigrated Homes)
         * 2. XML files inside `WEB-INF/extend/yyconfig/modules` (migrated Homes & manual overrides)
         * 3. Current project source `yyconfig/modules` XML files (local unsynced actions)
         *
         * Higher-priority sources override earlier entries by action name (matching `ActionConfigReader.read`).
         */
        @JvmStatic
        fun loadAllNccActionItemsFromHome(
            uapHomePath: String?,
            activeWebApp: String?,
            projectBasePath: String?,
            indicator: ProgressIndicator?
        ): List<NccActionItem> {
            if (uapHomePath.isNullOrBlank()) {
                return emptyList()
            }
            val profile = UapHomeProfileDetector.detect(uapHomePath) ?: return emptyList()
            val libDir = profile.resolveWebInfLibDir(activeWebApp)
            val extendDir = profile.resolveExtendDir(activeWebApp)
            val extendModulesDir = extendDir?.resolve("yyconfig")?.resolve("modules")?.normalize()

            val jarFiles = collectJarFiles(libDir)
            val extendXmlFiles = collectActionXmlFiles(extendModulesDir)
            val projectXmlFiles = collectProjectActionXmlFiles(projectBasePath)

            if (jarFiles.isEmpty() && extendXmlFiles.isEmpty() && projectXmlFiles.isEmpty()) {
                return emptyList()
            }

            val scopeKey = buildString {
                append(profile.homeDir)
                append('|')
                append(profile.resolveActiveWebAppName(activeWebApp))
                append('|')
                append(projectBasePath.orEmpty())
            }
            val stamp = computeCompositeStamp(scopeKey, jarFiles, extendXmlFiles, projectXmlFiles)
            val current = sharedCache
            if (current != null && current.stamp == stamp) {
                return current.items
            }

            val mergedByName = LinkedHashMap<String, NccActionItem>()
            val unnamedItems = ArrayList<NccActionItem>()

            // 1. Lowest priority: JAR-embedded yyconfig inside WEB-INF/lib (read-only, no extraction)
            for (jarFile in jarFiles) {
                indicator?.checkCanceled()
                parseActionsFromJar(jarFile, indicator) { action ->
                    mergeAction(action, mergedByName, unnamedItems)
                }
            }

            // 2. Medium priority: WEB-INF/extend/yyconfig/modules (migrated Homes / hotfix overrides)
            for (xmlFile in extendXmlFiles) {
                indicator?.checkCanceled()
                try {
                    for (action in ActionXmlParser.parse(xmlFile)) {
                        mergeAction(action, mergedByName, unnamedItems)
                    }
                } catch (_: Exception) {
                }
            }

            // 3. Highest priority: local project yyconfig/modules XML files
            for (xmlFile in projectXmlFiles) {
                indicator?.checkCanceled()
                try {
                    for (action in ActionXmlParser.parse(xmlFile)) {
                        mergeAction(action, mergedByName, unnamedItems)
                    }
                } catch (_: Exception) {
                }
            }

            val combined = ArrayList<NccActionItem>(mergedByName.size + unnamedItems.size)
            combined.addAll(mergedByName.values)
            combined.addAll(unnamedItems)
            val items = Collections.unmodifiableList(combined)
            sharedCache = ActionIndexCache(stamp, items)
            return items
        }

        private fun mergeAction(
            action: Action,
            mergedByName: MutableMap<String, NccActionItem>,
            unnamedItems: MutableList<NccActionItem>
        ) {
            val item = NccActionItem(action.name, action.label, action.clazz)
            val key = action.name?.trim().orEmpty()
            if (key.isNotEmpty()) {
                mergedByName[key] = item
            } else {
                unnamedItems.add(item)
            }
        }

        private fun collectJarFiles(libDir: Path?): List<File> {
            if (libDir == null || !Files.isDirectory(libDir)) {
                return emptyList()
            }
            return try {
                Files.list(libDir).use { stream ->
                    stream.filter { Files.isRegularFile(it) }
                        .filter {
                            val n = it.fileName.toString()
                            n.endsWith(".jar") && !n.contains("_src")
                        }
                        .sorted()
                        .map { it.toFile() }
                        .toList()
                }
            } catch (_: IOException) {
                emptyList()
            }
        }

        private fun collectActionXmlFiles(yyconfigModulesDir: Path?): List<File> {
            if (yyconfigModulesDir == null || !Files.isDirectory(yyconfigModulesDir)) {
                return emptyList()
            }
            return try {
                Files.walk(yyconfigModulesDir).use { walk ->
                    walk.filter { Files.isRegularFile(it) }
                        .filter { isActionXmlPath(it.toString()) }
                        .sorted()
                        .map { it.toFile() }
                        .toList()
                }
            } catch (_: IOException) {
                emptyList()
            }
        }

        private fun collectProjectActionXmlFiles(projectBasePath: String?): List<File> {
            if (projectBasePath.isNullOrBlank()) {
                return emptyList()
            }
            val root = Path.of(projectBasePath).toAbsolutePath().normalize()
            if (!Files.isDirectory(root)) {
                return emptyList()
            }
            val result = ArrayList<File>()
            try {
                Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        val name = dir.fileName?.toString().orEmpty()
                        if (dir != root && name in SKIPPED_PROJECT_DIRS) {
                            return FileVisitResult.SKIP_SUBTREE
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        val normalized = file.toString().replace('\\', '/')
                        if (normalized.contains("/yyconfig/modules/") && isActionXmlPath(normalized)) {
                            result.add(file.toFile())
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                        return FileVisitResult.CONTINUE
                    }
                })
            } catch (_: IOException) {
            }
            result.sortBy { it.path }
            return result
        }

        private fun isActionXmlPath(pathStr: String): Boolean {
            val normalized = pathStr.replace('\\', '/')
            return normalized.endsWith(".xml") && normalized.contains("action")
        }

        private fun parseActionsFromJar(
            jarFile: File,
            indicator: ProgressIndicator?,
            consumer: (Action) -> Unit
        ) {
            try {
                JarFile(jarFile).use { jar ->
                    if (jar.getJarEntry("yyconfig/") == null && jar.getJarEntry("yyconfig/modules/") == null) {
                        // Fast skip for JARs without yyconfig directory entry; still check if any entry starts with yyconfig/
                        val entries = jar.entries()
                        var parsedAny = false
                        while (entries.hasMoreElements()) {
                            indicator?.checkCanceled()
                            val entry = entries.nextElement()
                            if (entry.isDirectory) continue
                            val name = entry.name
                            if (name.startsWith("yyconfig/") && isActionXmlPath(name)) {
                                parsedAny = true
                                try {
                                    jar.getInputStream(entry).use { input ->
                                        for (action in ActionXmlParser.parse(input)) {
                                            consumer(action)
                                        }
                                    }
                                } catch (_: Exception) {
                                }
                            }
                        }
                        if (parsedAny) return
                        return
                    }
                    val entries = jar.entries()
                    while (entries.hasMoreElements()) {
                        indicator?.checkCanceled()
                        val entry = entries.nextElement()
                        if (entry.isDirectory) continue
                        val name = entry.name
                        if (name.startsWith("yyconfig/") && isActionXmlPath(name)) {
                            try {
                                jar.getInputStream(entry).use { input ->
                                    for (action in ActionXmlParser.parse(input)) {
                                        consumer(action)
                                    }
                                }
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        private fun computeCompositeStamp(
            scopeKey: String,
            jarFiles: List<File>,
            extendXmlFiles: List<File>,
            projectXmlFiles: List<File>
        ): DirectoryStamp {
            var count = 0
            var maxLastModified = 0L
            var totalBytes = 0L
            var pathHash = 1L
            fun accumulate(files: List<File>) {
                for (f in files) {
                    count++
                    val lm = f.lastModified()
                    if (lm > maxLastModified) {
                        maxLastModified = lm
                    }
                    totalBytes += f.length()
                    pathHash = 31L * pathHash + f.path.hashCode()
                }
            }
            accumulate(jarFiles)
            accumulate(extendXmlFiles)
            accumulate(projectXmlFiles)
            return DirectoryStamp(scopeKey, count, maxLastModified, totalBytes, pathHash)
        }
    }

    private data class DirectoryStamp(
        val rootPath: String,
        val fileCount: Int,
        val maxLastModified: Long,
        val totalBytes: Long,
        val pathHash: Long
    )

    private data class ActionIndexCache(val stamp: DirectoryStamp, val items: List<NccActionItem>)
}
