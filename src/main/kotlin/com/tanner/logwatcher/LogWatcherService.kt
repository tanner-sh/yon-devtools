package com.tanner.logwatcher

import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.Application
import com.intellij.openapi.application.ApplicationManager
import com.intellij.util.concurrency.AppExecutorUtil
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.ArrayDeque
import java.util.Queue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Predicate

class LogWatcherService : Disposable {

    @Volatile
    private var disposed = false

    @Volatile
    var isPaused: Boolean = false

    @Volatile
    private var watchVersion: Long = 0

    @Volatile
    private var consoleView: ConsoleView? = null

    @Volatile
    private var activeCharset: Charset = NC_LOG_CHARSET

    private val watchedFiles: MutableMap<Path, WatchedFileState> = ConcurrentHashMap()
    private val outputLock = Any()
    private val pendingOutput = ArrayDeque<String>()
    private var pendingChars: Int = 0
    private var droppedLines: Long = 0
    private val flushScheduled = AtomicBoolean(false)

    @Volatile
    private var uiFlushDispatcher: ((Runnable) -> Boolean) = { task ->
        val app: Application? = ApplicationManager.getApplication()
        if (app != null && !app.isDisposed) {
            app.invokeLater(task)
            true
        } else {
            false
        }
    }

    private val scanner: ScheduledExecutorService =
        AppExecutorUtil.createBoundedScheduledExecutorService("YonLogWatcherScanner", 1)
    private var scanTask: ScheduledFuture<*>? = null
    private val outputTask: ScheduledFuture<*> =
        AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay(
            { flushPendingOutput() }, 100, 100, TimeUnit.MILLISECONDS
        )

    internal var outputSink: ((String) -> Unit)? = null

    fun setConsoleView(consoleView: ConsoleView?) {
        this.consoleView = consoleView
    }

    @Synchronized
    fun restartWatching(rootDirectory: Path) {
        restartWatching(rootDirectory, NC_LOG_CHARSET, NC_LOG_FILE_FILTER)
    }

    @Synchronized
    fun restartWatching(
        rootDirectory: Path,
        charset: Charset?,
        fileFilter: Predicate<File>?
    ) {
        if (disposed) {
            return
        }
        val targetCharset = charset ?: NC_LOG_CHARSET
        val targetFilter = fileFilter ?: NC_LOG_FILE_FILTER
        this.activeCharset = targetCharset
        val normalizedRoot = rootDirectory.toAbsolutePath().normalize()
        val version = ++watchVersion
        scanner.execute {
            if (!isCurrentWatch(version)) {
                return@execute
            }
            resetWatcher()
            scanAndPollLogFiles(normalizedRoot, targetCharset, targetFilter, true, version)
            if (isCurrentWatch(version)) {
                scanTask = scanner.scheduleWithFixedDelay(
                    { scanAndPollLogFiles(normalizedRoot, targetCharset, targetFilter, false, version) },
                    500, 500, TimeUnit.MILLISECONDS
                )
                val status = if (Files.isDirectory(normalizedRoot))
                    "Log watcher started for directory: " else "Waiting for log directory: "
                appendLog(status + normalizedRoot)
            }
        }
    }

    private fun isCurrentWatch(version: Long): Boolean {
        return !disposed && watchVersion == version
    }

    private fun scanAndPollLogFiles(
        rootDirectory: Path,
        targetCharset: Charset,
        targetFilter: Predicate<File>,
        startAtEnd: Boolean,
        version: Long
    ) {
        if (!isCurrentWatch(version) || !Files.isDirectory(rootDirectory)) {
            return
        }
        val seenPaths = HashSet<Path>()
        var scanSucceeded = false
        try {
            Files.walk(rootDirectory).use { stream ->
                stream.filter { Files.isRegularFile(it) }
                    .filter { it.fileName.toString().endsWith(".log") }
                    .filter { targetFilter.test(it.toFile()) }
                    .forEach { file ->
                        val norm = file.toAbsolutePath().normalize()
                        seenPaths.add(norm)
                        registerLogFileIfAbsent(rootDirectory, norm, startAtEnd, version)
                    }
            }
            scanSucceeded = true
        } catch (e: Exception) {
            if (isCurrentWatch(version)) {
                appendLog("Failed to scan log directory: " + e.message)
            }
        }

        for (state in watchedFiles.values.toList()) {
            if (!isCurrentWatch(version)) {
                return
            }
            pollLogFile(state, targetCharset, version)
            if (scanSucceeded &&
                state.filePath !in seenPaths &&
                state.consecutiveMissingPolls >= MISSING_POLLS_BEFORE_EVICT
            ) {
                watchedFiles.remove(state.filePath, state)
            }
        }
    }

    private fun registerLogFileIfAbsent(
        rootDirectory: Path,
        file: Path,
        startAtEnd: Boolean,
        version: Long
    ) {
        val filePath = file.toAbsolutePath().normalize()
        if (!isCurrentWatch(version) || watchedFiles.containsKey(filePath)) {
            return
        }
        val displayName = try {
            rootDirectory.relativize(filePath).toString()
        } catch (ignored: IllegalArgumentException) {
            filePath.fileName.toString()
        }
        var initialOffset = 0L
        var initialIdentity: Any? = null
        try {
            val attrs = Files.readAttributes(filePath, BasicFileAttributes::class.java)
            initialIdentity = resolveFileIdentity(attrs)
            if (startAtEnd) {
                initialOffset = attrs.size()
            }
        } catch (ignored: IOException) {
            initialOffset = 0L
        }
        val state = WatchedFileState(filePath, displayName, initialOffset, initialIdentity)
        if (watchedFiles.putIfAbsent(filePath, state) == null) {
            appendLog("Watching log file: $filePath")
        }
    }

    @JvmOverloads
    fun pollSingleFileForTest(filePath: Path, targetCharset: Charset = activeCharset) {
        val norm = filePath.toAbsolutePath().normalize()
        val state = watchedFiles[norm] ?: return
        pollLogFile(state, targetCharset, watchVersion)
    }

    private fun pollLogFile(state: WatchedFileState, targetCharset: Charset, version: Long) {
        try {
            val attrs = Files.readAttributes(state.filePath, BasicFileAttributes::class.java)
            if (!attrs.isRegularFile) {
                return
            }
            val currentIdentity = resolveFileIdentity(attrs)
            val replaced = (state.fileIdentity != null && currentIdentity != null && currentIdentity != state.fileIdentity) ||
                (state.missingSinceLastPoll && currentIdentity != null)
            if (replaced) {
                state.offset = 0L
                state.pendingLineBytes.reset()
                state.discardingOversizedLine = false
            }
            state.fileIdentity = currentIdentity
            state.missingSinceLastPoll = false
            state.consecutiveMissingPolls = 0

            FileChannel.open(state.filePath, StandardOpenOption.READ).use { channel ->
                val size = channel.size()
                if (size < state.offset) {
                    state.offset = 0L
                    state.pendingLineBytes.reset()
                    state.discardingOversizedLine = false
                }
                if (size == state.offset) {
                    return
                }
                channel.position(state.offset)
                val buffer = ByteBuffer.allocate(8192)
                while (isCurrentWatch(version)) {
                    buffer.clear()
                    val read = channel.read(buffer)
                    if (read <= 0) {
                        break
                    }
                    state.offset += read.toLong()
                    buffer.flip()
                    while (buffer.hasRemaining()) {
                        val b = buffer.get()
                        if (b == '\n'.code.toByte()) {
                            if (state.discardingOversizedLine) {
                                state.discardingOversizedLine = false
                            } else {
                                emitLine(state, targetCharset, version)
                            }
                        } else if (!state.discardingOversizedLine) {
                            state.pendingLineBytes.write(b.toInt())
                            if (state.pendingLineBytes.size() >= MAX_SINGLE_LINE_BYTES) {
                                emitLine(state, targetCharset, version, truncatedSuffix = " … [单行超长已截断]")
                                state.discardingOversizedLine = true
                            }
                        }
                    }
                }
            }
        } catch (ignored: NoSuchFileException) {
            // Rotated or deleted mid-poll; reset offset so if a new file reappears at the same path
            // (even reusing the same inode) we always read from the beginning.
            state.offset = 0L
            state.pendingLineBytes.reset()
            state.discardingOversizedLine = false
            state.fileIdentity = null
            state.missingSinceLastPoll = true
            state.consecutiveMissingPolls++
        } catch (e: IOException) {
            if (isCurrentWatch(version)) {
                appendLog("[" + state.displayName + "] " + e.message)
            }
        }
    }

    private fun emitLine(
        state: WatchedFileState,
        targetCharset: Charset,
        version: Long,
        truncatedSuffix: String = ""
    ) {
        val raw = state.pendingLineBytes.toByteArray()
        state.pendingLineBytes.reset()
        var len = raw.size
        if (len > 0 && raw[len - 1] == '\r'.code.toByte()) {
            len--
        }
        if (isCurrentWatch(version)) {
            val line = String(raw, 0, len, targetCharset) + truncatedSuffix
            appendLog("[" + state.displayName + "] " + line)
        }
    }

    @Synchronized
    fun stopWatching() {
        if (disposed) {
            return
        }
        val version = ++watchVersion
        scanner.execute {
            if (isCurrentWatch(version)) {
                resetWatcher()
                appendLog("Log watcher stopped.")
            }
        }
    }

    private fun resetWatcher() {
        val task = scanTask
        if (task != null) {
            task.cancel(false)
            scanTask = null
        }
        watchedFiles.clear()
    }

    fun appendLog(message: String?) {
        if (message == null || disposed) {
            return
        }
        val clipped = if (message.length > MAX_PENDING_CHARS) {
            message.substring(0, MAX_PENDING_CHARS)
        } else {
            message
        }
        synchronized(outputLock) {
            while (pendingOutput.isNotEmpty() &&
                (pendingOutput.size >= MAX_PENDING_LINES || pendingChars + clipped.length > MAX_PENDING_CHARS)
            ) {
                val evicted = pendingOutput.pollFirst()
                if (evicted != null) {
                    pendingChars = (pendingChars - evicted.length).coerceAtLeast(0)
                    droppedLines++
                }
            }
            pendingOutput.addLast(clipped)
            pendingChars += clipped.length
        }
    }

    fun setUiFlushDispatcherForTest(dispatcher: ((Runnable) -> Boolean)?) {
        this.uiFlushDispatcher = dispatcher ?: { task ->
            val app: Application? = ApplicationManager.getApplication()
            if (app != null && !app.isDisposed) {
                app.invokeLater(task)
                true
            } else {
                false
            }
        }
    }

    fun hasScheduledUiFlush(): Boolean = flushScheduled.get()

    fun flushPendingOutputForTest() {
        flushPendingOutput()
    }

    private fun hasPendingOutputToFlush(): Boolean {
        synchronized(outputLock) {
            return pendingOutput.isNotEmpty() || droppedLines > 0L
        }
    }

    private fun flushPendingOutput() {
        val targetConsole = consoleView
        if (targetConsole == null || disposed || isPaused || !hasPendingOutputToFlush()) {
            return
        }
        if (!flushScheduled.compareAndSet(false, true)) {
            return
        }
        var submitted = false
        try {
            submitted = uiFlushDispatcher.invoke(Runnable {
                try {
                    if (disposed || isPaused) {
                        return@Runnable
                    }
                    val activeConsole = consoleView ?: return@Runnable
                    if (activeConsole !== targetConsole) {
                        return@Runnable
                    }
                    val text = drainBufferedBatch(500, MAX_DRAIN_BATCH_CHARS)
                    if (text.isNotEmpty() && !disposed && !isPaused && consoleView === activeConsole) {
                        outputSink?.invoke(text) ?: activeConsole.print(text, ConsoleViewContentType.NORMAL_OUTPUT)
                    }
                } finally {
                    flushScheduled.set(false)
                }
            })
        } finally {
            if (!submitted) {
                flushScheduled.set(false)
            }
        }
    }

    @JvmOverloads
    fun drainBufferedBatch(limit: Int, maxChars: Int = MAX_DRAIN_BATCH_CHARS): String {
        synchronized(outputLock) {
            if (pendingOutput.isEmpty() && droppedLines == 0L) {
                return ""
            }
            val batch = StringBuilder()
            if (droppedLines > 0) {
                batch.append("[提示] 暂停或高吞吐期间已省略 ")
                    .append(droppedLines)
                    .append(" 行旧日志\n")
                droppedLines = 0
            }
            var count = 0
            var drainedChars = 0
            while (count < limit && pendingOutput.isNotEmpty()) {
                val next = pendingOutput.peekFirst() ?: break
                if (count > 0 && drainedChars + next.length > maxChars) {
                    break
                }
                pendingOutput.pollFirst()
                pendingChars = (pendingChars - next.length).coerceAtLeast(0)
                batch.append(next).append('\n')
                drainedChars += next.length
                count++
            }
            return batch.toString()
        }
    }

    fun pendingLineCount(): Int {
        synchronized(outputLock) {
            return pendingOutput.size
        }
    }

    fun pendingCharCount(): Int {
        synchronized(outputLock) {
            return pendingChars
        }
    }

    fun droppedLineCount(): Long {
        synchronized(outputLock) {
            return droppedLines
        }
    }

    fun watchedFileCount(): Int {
        return watchedFiles.size
    }

    fun logCharset(): Charset {
        return activeCharset
    }

    @Synchronized
    override fun dispose() {
        if (disposed) {
            return
        }
        disposed = true
        outputTask.cancel(false)
        resetWatcher()
        scanner.shutdownNow()
        synchronized(outputLock) {
            pendingOutput.clear()
            pendingChars = 0
            droppedLines = 0
        }
        outputSink = null
        consoleView = null
    }

    private fun resolveFileIdentity(attrs: BasicFileAttributes): Any? {
        attrs.fileKey()?.let { return it }
        val createdMillis = attrs.creationTime()?.toMillis() ?: 0L
        return if (createdMillis > 0L) createdMillis else null
    }

    private class WatchedFileState(
        val filePath: Path,
        val displayName: String,
        var offset: Long,
        var fileIdentity: Any? = null
    ) {
        var missingSinceLastPoll: Boolean = false
        var consecutiveMissingPolls: Int = 0
        var discardingOversizedLine: Boolean = false
        val pendingLineBytes = ByteArrayOutputStream(256)
    }

    companion object {
        const val MISSING_POLLS_BEFORE_EVICT = 2
        const val MAX_PENDING_LINES = 5000
        const val MAX_SINGLE_LINE_BYTES = 256 * 1024
        const val MAX_PENDING_CHARS = 8 * 1024 * 1024
        const val MAX_DRAIN_BATCH_CHARS = 512 * 1024

        @JvmField
        val NC_LOG_CHARSET: Charset = Charset.forName("GB2312")

        @JvmField
        val YMS_LOG_CHARSET: Charset = StandardCharsets.UTF_8

        @JvmField
        val NC_LOG_FILE_FILTER: Predicate<File> = Predicate { file -> "nc-log.log" == file.name }

        @JvmField
        val YMS_LOG_FILE_FILTER: Predicate<File> = Predicate { file -> file.name.endsWith(".log") }

        @JvmStatic
        @JvmOverloads
        fun drainMessages(messages: Queue<String>, limit: Int, maxChars: Int = MAX_DRAIN_BATCH_CHARS): String {
            val batch = StringBuilder()
            var count = 0
            var drainedChars = 0
            while (count < limit) {
                val next = messages.peek() ?: break
                if (count > 0 && drainedChars + next.length > maxChars) {
                    break
                }
                val message = messages.poll() ?: break
                batch.append(message).append('\n')
                drainedChars += message.length
                count++
            }
            return batch.toString()
        }
    }
}
