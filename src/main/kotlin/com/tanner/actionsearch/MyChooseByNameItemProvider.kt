package com.tanner.actionsearch

import com.intellij.ide.util.gotoByName.ChooseByNameItemProvider
import com.intellij.ide.util.gotoByName.ChooseByNameViewModel
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.util.Processor
import com.intellij.util.containers.ContainerUtil
import com.tanner.actionsearch.entity.Action
import com.tanner.base.UapProjectEnvironment
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Collections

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
            return loadAllNccActionItemsFromHome(instance.uapHomePath, indicator)
        }

        @JvmStatic
        fun loadAllNccActionItemsFromHome(uapHomePath: String?, indicator: ProgressIndicator?): List<NccActionItem> {
            if (uapHomePath == null || uapHomePath.isBlank()) {
                return emptyList()
            }
            val yyconfigPath = Paths.get(uapHomePath)
                .resolve(Paths.get("hotwebs", "nccloud", "WEB-INF", "extend", "yyconfig", "modules"))
                .toAbsolutePath()
                .normalize()
            if (!Files.isDirectory(yyconfigPath)) {
                return emptyList()
            }

            val xmlFiles: List<File> = try {
                Files.walk(yyconfigPath).use { walk ->
                    walk.filter { Files.isRegularFile(it) }
                        .filter { it.fileName.toString().endsWith(".xml") && it.toString().contains("action") }
                        .map { it.toFile() }
                        .toList()
                }
            } catch (ignored: IOException) {
                return emptyList()
            }

            val stamp = computeStamp(yyconfigPath, xmlFiles)
            val current = sharedCache
            if (current != null && current.stamp == stamp) {
                return current.items
            }

            val actionList = ArrayList<Action>()
            for (actionFile in xmlFiles) {
                indicator?.checkCanceled()
                try {
                    actionList.addAll(ActionXmlParser.parse(actionFile))
                } catch (ignored: Exception) {
                }
            }
            val items: List<NccActionItem> = Collections.unmodifiableList(
                actionList.map { a -> NccActionItem(a.name, a.label, a.clazz) }
            )
            sharedCache = ActionIndexCache(stamp, items)
            return items
        }

        private fun computeStamp(root: Path, files: List<File>): DirectoryStamp {
            var maxLastModified = 0L
            var totalBytes = 0L
            var pathHash = 1L
            for (f in files) {
                val lm = f.lastModified()
                if (lm > maxLastModified) {
                    maxLastModified = lm
                }
                totalBytes += f.length()
                pathHash = 31L * pathHash + f.path.hashCode()
            }
            return DirectoryStamp(root.toString(), files.size, maxLastModified, totalBytes, pathHash)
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
