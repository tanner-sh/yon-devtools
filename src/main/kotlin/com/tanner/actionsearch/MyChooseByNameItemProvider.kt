package com.tanner.actionsearch

import com.intellij.ide.util.gotoByName.ChooseByNameItemProvider
import com.intellij.ide.util.gotoByName.ChooseByNameViewModel
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.util.Processor
import com.intellij.openapi.progress.ProcessCanceledException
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
        for (item in allItems) {
            cancelled.checkCanceled()
            if (matches(item, normalizedPattern) && !consumer.process(item)) return false
        }
        return true
    }

    companion object {

        private val SKIPPED_PROJECT_DIRS = setOf(
            ".git", ".idea", ".gradle", "build", "target", "out", "node_modules"
        )

        @JvmStatic
        fun matches(item: NccActionItem, normalizedPattern: String): Boolean = item.matches(normalizedPattern)

        @JvmStatic
        fun loadAllNccActionItems(project: Project?, indicator: ProgressIndicator?): List<NccActionItem> {
            if (project == null || project.isDisposed) {
                return emptyList()
            }
            val instance = UapProjectEnvironment.getInstance(project) ?: return emptyList()
            val cache = project.getService(ProjectSearchIndexes::class.java).actions
            val home = instance.uapHomePath
            if (home.isBlank()) {
                cache.clear()
                return emptyList()
            }
            return cache.load(home, instance.activeWebApp, project.basePath, indicator)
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
            return scan(uapHomePath, activeWebApp, projectBasePath, indicator) { _, parse -> parse() }
        }

        internal fun scan(
            uapHomePath: String,
            activeWebApp: String?,
            projectBasePath: String?,
            indicator: ProgressIndicator?,
            read: (File, () -> List<NccActionItem>) -> List<NccActionItem>
        ): List<NccActionItem> {
            val profile = UapHomeProfileDetector.detect(uapHomePath) ?: return emptyList()
            val libDir = profile.resolveWebInfLibDir(activeWebApp)
            val extendDir = profile.resolveExtendDir(activeWebApp)
            val extendModulesDir = extendDir?.resolve("yyconfig")?.resolve("modules")?.normalize()

            val merged = LinkedHashMap<String, NccActionItem>()
            val unnamed = ArrayList<NccActionItem>()
            fun include(files: List<File>, jar: Boolean) {
                for (file in files) {
                    indicator?.checkCanceled()
                    val items = read(file) {
                        val result = ArrayList<NccActionItem>()
                        fun add(action: Action) {
                            result.add(NccActionItem(action.name, action.label, action.clazz))
                        }
                        try {
                            if (jar) parseActionsFromJar(file, indicator, ::add)
                            else ActionXmlParser.parse(file).forEach(::add)
                        } catch (e: ProcessCanceledException) {
                            throw e
                        } catch (_: Exception) {
                            // A broken source should not prevent searching other modules.
                        }
                        result
                    }
                    for (item in items) {
                        val name = item.name?.trim().orEmpty()
                        if (name.isEmpty()) unnamed.add(item) else merged[name] = item
                    }
                }
            }
            include(collectJarFiles(libDir, indicator), true)
            include(collectActionXmlFiles(extendModulesDir, indicator), false)
            include(collectProjectActionXmlFiles(projectBasePath, indicator), false)
            return Collections.unmodifiableList(merged.values + unnamed)
        }

        private fun collectJarFiles(libDir: Path?, indicator: ProgressIndicator?): List<File> {
            if (libDir == null || !Files.isDirectory(libDir)) {
                return emptyList()
            }
            return try {
                Files.list(libDir).use { stream ->
                    stream.peek { indicator?.checkCanceled() }.filter { Files.isRegularFile(it) }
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

        private fun collectActionXmlFiles(yyconfigModulesDir: Path?, indicator: ProgressIndicator?): List<File> {
            if (yyconfigModulesDir == null || !Files.isDirectory(yyconfigModulesDir)) {
                return emptyList()
            }
            return try {
                Files.walk(yyconfigModulesDir).use { walk ->
                    walk.peek { indicator?.checkCanceled() }.filter { Files.isRegularFile(it) }
                        .filter { isActionXmlPath(it.toString()) }
                        .sorted()
                        .map { it.toFile() }
                        .toList()
                }
            } catch (_: IOException) {
                emptyList()
            }
        }

        private fun collectProjectActionXmlFiles(projectBasePath: String?, indicator: ProgressIndicator?): List<File> {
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
                        indicator?.checkCanceled()
                        val name = dir.fileName?.toString().orEmpty()
                        if (dir != root && name in SKIPPED_PROJECT_DIRS) {
                            return FileVisitResult.SKIP_SUBTREE
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        indicator?.checkCanceled()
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
            JarFile(jarFile).use { jar ->
                val entries = jar.entries()
                while (entries.hasMoreElements()) {
                    indicator?.checkCanceled()
                    val entry = entries.nextElement()
                    if (entry.isDirectory || !entry.name.startsWith("yyconfig/") || !isActionXmlPath(entry.name)) continue
                    try {
                        jar.getInputStream(entry).use { input -> ActionXmlParser.parse(input).forEach(consumer) }
                    } catch (e: ProcessCanceledException) {
                        throw e
                    } catch (_: Exception) {
                        // Keep parsing the remaining XML entries.
                    }
                }
            }
        }
    }
}
