package com.tanner.logwatcher;

import com.intellij.execution.ui.ConsoleView;
import com.intellij.execution.ui.ConsoleViewContentType;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.Application;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.util.concurrency.AppExecutorUtil;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Stream;

public class LogWatcherService implements Disposable {

    static final int MAX_PENDING_LINES = 5000;
    public static final Charset NC_LOG_CHARSET = Charset.forName("GB2312");
    public static final Charset YMS_LOG_CHARSET = StandardCharsets.UTF_8;
    public static final Predicate<File> NC_LOG_FILE_FILTER = file -> "nc-log.log".equals(file.getName());
    public static final Predicate<File> YMS_LOG_FILE_FILTER = file -> file.getName().endsWith(".log");

    private volatile boolean disposed;
    private volatile boolean paused;
    private volatile long watchVersion;
    private volatile ConsoleView consoleView;
    private volatile Charset activeCharset = NC_LOG_CHARSET;

    private final Map<Path, WatchedFileState> watchedFiles = new ConcurrentHashMap<>();
    private final Object outputLock = new Object();
    private final ArrayDeque<String> pendingOutput = new ArrayDeque<>();
    private long droppedLines;

    private final ScheduledExecutorService scanner =
            AppExecutorUtil.createBoundedScheduledExecutorService("YonLogWatcherScanner", 1);
    private ScheduledFuture<?> scanTask;
    private final ScheduledFuture<?> outputTask =
            AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay(
                    this::flushPendingOutput, 100, 100, TimeUnit.MILLISECONDS);

    public void setConsoleView(ConsoleView consoleView) {
        this.consoleView = consoleView;
    }

    public synchronized void restartWatching(Path rootDirectory) {
        restartWatching(rootDirectory, NC_LOG_CHARSET, NC_LOG_FILE_FILTER);
    }

    public synchronized void restartWatching(
            Path rootDirectory,
            Charset charset,
            Predicate<File> fileFilter
    ) {
        if (disposed) {
            return;
        }
        Charset targetCharset = charset != null ? charset : NC_LOG_CHARSET;
        Predicate<File> targetFilter = fileFilter != null ? fileFilter : NC_LOG_FILE_FILTER;
        this.activeCharset = targetCharset;
        Path normalizedRoot = rootDirectory.toAbsolutePath().normalize();
        long version = ++watchVersion;
        scanner.execute(() -> {
            if (!isCurrentWatch(version)) {
                return;
            }
            resetWatcher();
            scanAndPollLogFiles(normalizedRoot, targetCharset, targetFilter, true, version);
            if (isCurrentWatch(version)) {
                scanTask = scanner.scheduleWithFixedDelay(
                        () -> scanAndPollLogFiles(normalizedRoot, targetCharset, targetFilter, false, version),
                        500, 500, TimeUnit.MILLISECONDS);
                String status = Files.isDirectory(normalizedRoot)
                        ? "Log watcher started for directory: " : "Waiting for log directory: ";
                appendLog(status + normalizedRoot);
            }
        });
    }

    private boolean isCurrentWatch(long version) {
        return !disposed && watchVersion == version;
    }

    private void scanAndPollLogFiles(
            Path rootDirectory,
            Charset targetCharset,
            Predicate<File> targetFilter,
            boolean startAtEnd,
            long version
    ) {
        if (!isCurrentWatch(version) || !Files.isDirectory(rootDirectory)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(rootDirectory)) {
            stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".log"))
                    .filter(path -> targetFilter.test(path.toFile()))
                    .forEach(path -> registerLogFileIfAbsent(rootDirectory, path, startAtEnd, version));
        } catch (Exception e) {
            if (isCurrentWatch(version)) {
                appendLog("Failed to scan log directory: " + e.getMessage());
            }
        }

        for (WatchedFileState state : watchedFiles.values()) {
            if (!isCurrentWatch(version)) {
                return;
            }
            pollLogFile(state, targetCharset, version);
        }
    }

    private void registerLogFileIfAbsent(
            Path rootDirectory,
            Path file,
            boolean startAtEnd,
            long version
    ) {
        Path filePath = file.toAbsolutePath().normalize();
        if (!isCurrentWatch(version) || watchedFiles.containsKey(filePath)) {
            return;
        }
        String displayName;
        try {
            displayName = rootDirectory.relativize(filePath).toString();
        } catch (IllegalArgumentException ignored) {
            displayName = filePath.getFileName().toString();
        }
        long initialOffset = 0L;
        if (startAtEnd) {
            try {
                initialOffset = Files.size(filePath);
            } catch (IOException ignored) {
                initialOffset = 0L;
            }
        }
        WatchedFileState state = new WatchedFileState(filePath, displayName, initialOffset);
        if (watchedFiles.putIfAbsent(filePath, state) == null) {
            appendLog("Watching log file: " + filePath);
        }
    }

    private void pollLogFile(WatchedFileState state, Charset targetCharset, long version) {
        if (!Files.isRegularFile(state.filePath)) {
            return;
        }
        try (FileChannel channel = FileChannel.open(state.filePath, StandardOpenOption.READ)) {
            long size = channel.size();
            if (size < state.offset) {
                state.offset = 0L;
                state.pendingLineBytes.reset();
            }
            if (size == state.offset) {
                return;
            }
            channel.position(state.offset);
            ByteBuffer buffer = ByteBuffer.allocate(8192);
            while (isCurrentWatch(version)) {
                buffer.clear();
                int read = channel.read(buffer);
                if (read <= 0) {
                    break;
                }
                state.offset += read;
                buffer.flip();
                while (buffer.hasRemaining()) {
                    byte b = buffer.get();
                    if (b == '\n') {
                        emitLine(state, targetCharset, version);
                    } else {
                        state.pendingLineBytes.write(b);
                    }
                }
            }
        } catch (NoSuchFileException ignored) {
            // Rotated or deleted mid-poll; keep watching in case it reappears.
        } catch (IOException e) {
            if (isCurrentWatch(version)) {
                appendLog("[" + state.displayName + "] " + e.getMessage());
            }
        }
    }

    private void emitLine(WatchedFileState state, Charset targetCharset, long version) {
        byte[] raw = state.pendingLineBytes.toByteArray();
        state.pendingLineBytes.reset();
        int len = raw.length;
        if (len > 0 && raw[len - 1] == '\r') {
            len--;
        }
        if (isCurrentWatch(version)) {
            String line = new String(raw, 0, len, targetCharset);
            appendLog("[" + state.displayName + "] " + line);
        }
    }

    public synchronized void stopWatching() {
        if (disposed) {
            return;
        }
        long version = ++watchVersion;
        scanner.execute(() -> {
            if (isCurrentWatch(version)) {
                resetWatcher();
                appendLog("Log watcher stopped.");
            }
        });
    }

    private void resetWatcher() {
        if (scanTask != null) {
            scanTask.cancel(false);
            scanTask = null;
        }
        watchedFiles.clear();
    }

    public void appendLog(String message) {
        if (message == null || disposed) {
            return;
        }
        synchronized (outputLock) {
            if (pendingOutput.size() >= MAX_PENDING_LINES) {
                pendingOutput.pollFirst();
                droppedLines++;
            }
            pendingOutput.addLast(message);
        }
    }

    public void setPaused(boolean paused) {
        this.paused = paused;
    }

    public boolean isPaused() {
        return paused;
    }

    private void flushPendingOutput() {
        ConsoleView currentConsole = consoleView;
        if (currentConsole == null || disposed || paused) {
            return;
        }
        String text = drainBufferedBatch(500);
        if (text.isEmpty()) {
            return;
        }
        Application app = ApplicationManager.getApplication();
        if (app != null) {
            app.invokeLater(() -> {
                if (!disposed) {
                    currentConsole.print(text, ConsoleViewContentType.NORMAL_OUTPUT);
                }
            });
        }
    }

    String drainBufferedBatch(int limit) {
        synchronized (outputLock) {
            if (pendingOutput.isEmpty() && droppedLines == 0) {
                return "";
            }
            StringBuilder batch = new StringBuilder();
            if (droppedLines > 0) {
                batch.append("[提示] 暂停或高吞吐期间已省略 ")
                        .append(droppedLines)
                        .append(" 行旧日志\n");
                droppedLines = 0;
            }
            batch.append(drainMessages(pendingOutput, limit));
            return batch.toString();
        }
    }

    int pendingLineCount() {
        synchronized (outputLock) {
            return pendingOutput.size();
        }
    }

    long droppedLineCount() {
        synchronized (outputLock) {
            return droppedLines;
        }
    }

    static String drainMessages(Queue<String> messages, int limit) {
        StringBuilder batch = new StringBuilder();
        int count = 0;
        String message;
        while (count < limit && (message = messages.poll()) != null) {
            batch.append(message).append('\n');
            count++;
        }
        return batch.toString();
    }

    int watchedFileCount() {
        return watchedFiles.size();
    }

    Charset logCharset() {
        return activeCharset;
    }

    @Override
    public synchronized void dispose() {
        if (disposed) {
            return;
        }
        disposed = true;
        outputTask.cancel(false);
        resetWatcher();
        scanner.shutdownNow();
        synchronized (outputLock) {
            pendingOutput.clear();
            droppedLines = 0;
        }
        consoleView = null;
    }

    private static final class WatchedFileState {
        final Path filePath;
        final String displayName;
        long offset;
        final ByteArrayOutputStream pendingLineBytes = new ByteArrayOutputStream(256);

        WatchedFileState(Path filePath, String displayName, long offset) {
            this.filePath = filePath;
            this.displayName = displayName;
            this.offset = offset;
        }
    }
}
