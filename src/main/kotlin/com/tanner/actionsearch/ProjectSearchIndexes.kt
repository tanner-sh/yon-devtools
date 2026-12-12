package com.tanner.actionsearch

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.tanner.langsearch.SearchAction
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@Service(Service.Level.PROJECT)
class ProjectSearchIndexes : Disposable {
    val actions = ActionFileCache()
    val languages = SearchAction.Index()

    init {
        ApplicationManager.getApplication().messageBus.connect(this)
            .subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    val paths = events.asSequence().map { it.path }
                    actions.invalidate(paths)
                    languages.invalidate(paths.filter { it.endsWith(".jar") && it.contains("/langlib/") }.toSet())
                }
            })
    }

    override fun dispose() = clear()

    fun clear() {
        actions.clear()
        languages.clear()
    }
}

/** VFS events invalidate immediately. External Home directories may be outside IDE file watches. */
class ActionFileCache {
    private data class Scope(val home: String, val app: String?, val project: String?)
    private class Source(val modified: Long, val size: Long, val items: List<NccActionItem>)
    private data class Snapshot(
        val scope: Scope,
        val files: Map<String, Source>,
        val items: List<NccActionItem>,
        val checkedAt: Long,
        val dirty: Set<String> = emptySet()
    )

    private val state = AtomicReference<Snapshot?>()

    fun clear() = state.set(null)

    fun invalidate(paths: Sequence<String>) {
        val current = state.get() ?: return
        val changed = paths.filter { path ->
            (path.startsWith(current.scope.home) || current.scope.project?.let { path.startsWith(it) } == true) &&
                (path in current.files || path.contains("/yyconfig/") || path.endsWith("/yyconfig") ||
                    path.contains("/WEB-INF/lib/") || path.endsWith("/WEB-INF/lib") || path.endsWith("/web.xml"))
        }.toSet()
        if (changed.isNotEmpty()) {
            state.updateAndGet { snapshot ->
                if (snapshot == null || snapshot.dirty.size + changed.size > 4096) null
                else snapshot.copy(dirty = snapshot.dirty + changed)
            }
        }
    }

    fun load(home: String, app: String?, project: String?, indicator: ProgressIndicator?): List<NccActionItem> {
        indicator?.checkCanceled()
        val scope = Scope(home.replace(File.separatorChar, '/'), app, project?.replace(File.separatorChar, '/'))
        val before = state.get()
        val cached = before?.takeIf { it.scope == scope }
        if (cached != null && cached.dirty.isEmpty() &&
            System.nanoTime() - cached.checkedAt < TimeUnit.SECONDS.toNanos(2)
        ) return cached.items

        val files = LinkedHashMap<String, Source>()
        val items = MyChooseByNameItemProvider.scan(home, app, project, indicator) { file, parse ->
            val path = file.invariantSeparatorsPath
            val modified = file.lastModified()
            val size = file.length()
            val previous = cached?.files?.get(path)
            val source = if (previous != null && previous.modified == modified && previous.size == size &&
                path !in cached.dirty
            ) previous else Source(modified, size, parse())
            files[path] = source
            source.items
        }
        // A change during the scan must not be overwritten by its stale result.
        state.compareAndSet(before, Snapshot(scope, files, items, System.nanoTime()))
        return items
    }
}
