package com.tanner.logwatcher;

import com.intellij.execution.ui.ConsoleView;
import com.intellij.execution.ui.ConsoleViewContentType;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.input.Tailer;
import org.apache.commons.io.input.TailerListenerAdapter;

import java.io.File;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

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
    private final List<Tailer> tailers = new ArrayList<>();
    private final Set<Path> watchedFiles = ConcurrentHashMap.newKeySet();
    private final Object outputLock = new Object();
    private final ArrayDeque<String> pendingOutput = new ArrayDeque<>();
    private long droppedLines;
    private final ScheduledExecutorService scanner = Executors.newSingleThreadScheduledExecutor(
            runnable -> {
                Thread thread = new Thread(runnable, "uap-log-watcher-scanner");
                thread.setDaemon(true);
                return thread;
            });
    private final ScheduledExecutorService outputDispatcher =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "uap-log-watcher-output");
                thread.setDaemon(true);
                return thread;
            });
    // The scanner owns the registered tailers and the scheduled scan.
    private ScheduledFuture<?> scanTask;
    private final ScheduledFuture<?> outputTask = outputDispatcher.scheduleAtFixedRate(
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
            scanLogFiles(normalizedRoot, targetCharset, targetFilter, true, version);
            if (isCurrentWatch(version)) {
                scanTask = scanner.scheduleWithFixedDelay(
                        () -> scanLogFiles(normalizedRoot, targetCharset, targetFilter, false, version),
                        1, 1, TimeUnit.SECONDS);
                String status = Files.isDirectory(normalizedRoot)
                        ? "Log watcher started for directory: " : "Waiting for log directory: ";
                appendLog(status + normalizedRoot);
            }
        });
    }

    private boolean isCurrentWatch(long version) {
        return !disposed && watchVersion == version;
    }

    private void scanLogFiles(
            Path rootDirectory,
            Charset targetCharset,
            Predicate<File> targetFilter,
            boolean startAtEnd,
            long version
    ) {
        if (!isCurrentWatch(version) || !Files.isDirectory(rootDirectory)) {
            return;
        }
        try {
            Collection<File> logFiles = FileUtils.listFiles(rootDirectory.toFile(),
                    new String[]{"log"}, true);
            logFiles.stream()
                    .filter(targetFilter)
                    .forEach(file -> addLogFile(rootDirectory, file, targetCharset, startAtEnd, version));
        } catch (Exception e) {
            if (isCurrentWatch(version)) {
                appendLog("Failed to scan log directory: " + e.getMessage());
            }
        }
    }

    private void addLogFile(
            Path rootDirectory,
            File file,
            Charset targetCharset,
            boolean startAtEnd,
            long version
    ) {
        Path filePath = file.toPath().toAbsolutePath().normalize();
        if (!isCurrentWatch(version) || !watchedFiles.add(filePath)) {
            return;
        }
        String displayName;
        try {
            displayName = rootDirectory.relativize(filePath).toString();
        } catch (IllegalArgumentException ignored) {
            displayName = file.getName();
        }
        String logName = displayName;
        Tailer tailer;
        try {
            tailer = Tailer.builder()
                    .setFile(file)
                    .setCharset(targetCharset)
                    .setTailerListener(new TailerListenerAdapter() {
                        @Override
                        public void handle(String line) {
                            if (isCurrentWatch(version)) {
                                appendLog("[" + logName + "] " + line);
                            }
                        }

                        @Override
                        public void handle(Exception exception) {
                            handle(exception.getMessage());
                        }
                    })
                    .setDelayDuration(Duration.ofSeconds(1))
                    .setTailFromEnd(startAtEnd)
                    .setReOpen(false)
                    .setBufferSize(8192)
                    .setStartThread(false)
                    .get();
        } catch (Exception exception) {
            watchedFiles.remove(filePath);
            appendLog("Failed to watch log file " + filePath + ": "
                    + exception.getMessage());
            return;
        }
        Thread thread = new Thread(tailer, "log-watcher-" + filePath.hashCode());
        thread.setDaemon(true);
        tailers.add(tailer);
        thread.start();
        appendLog("Watching log file: " + filePath);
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
        for (Tailer tailer : tailers) {
            tailer.close();
        }
        tailers.clear();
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
        ApplicationManager.getApplication().invokeLater(
                () -> {
                    if (!disposed) {
                        currentConsole.print(text,
                                ConsoleViewContentType.NORMAL_OUTPUT);
                    }
                }
        );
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
        scanner.execute(this::resetWatcher);
        scanner.shutdown();
        outputTask.cancel(false);
        outputDispatcher.shutdownNow();
        synchronized (outputLock) {
            pendingOutput.clear();
            droppedLines = 0;
        }
        consoleView = null;
    }

}
