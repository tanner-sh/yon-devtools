package com.tanner.logwatcher;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.junit.Assert.assertEquals;

public class LogWatcherServiceTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void discoversLogDirectoryAndFileCreatedAfterStartup() throws Exception {
        Path logDirectory = temporaryFolder.getRoot().toPath().resolve("nclogs");
        LogWatcherService watcher = new LogWatcherService();
        try {
            watcher.restartWatching(logDirectory);
            Files.createDirectories(logDirectory.resolve("server"));
            Files.writeString(logDirectory.resolve("server/nc-log.log"), "启动成功\n",
                    Charset.forName("GB2312"));

            awaitWatchCount(watcher, 1);
            assertEquals(Charset.forName("GB2312"), watcher.logCharset());
        } finally {
            watcher.dispose();
        }
    }

    @Test
    public void refreshKeepsOnlyTheNewestDirectoryAndStopPreventsRediscovery() throws Exception {
        Path oldRoot = temporaryFolder.newFolder("old").toPath();
        Path newRoot = temporaryFolder.newFolder("new").toPath();
        LogWatcherService watcher = new LogWatcherService();
        try {
            Files.createFile(oldRoot.resolve("nc-log.log"));
            watcher.restartWatching(oldRoot);
            awaitWatchCount(watcher, 1);

            watcher.restartWatching(oldRoot);
            watcher.restartWatching(newRoot);
            awaitWatchCount(watcher, 0);
            Files.createFile(Files.createDirectory(oldRoot.resolve("late")).resolve("nc-log.log"));
            Files.createFile(newRoot.resolve("nc-log.log"));
            awaitWatchCount(watcher, 1);
            Files.createFile(Files.createDirectory(newRoot.resolve("next")).resolve("nc-log.log"));
            awaitWatchCount(watcher, 2);

            watcher.stopWatching();
            awaitWatchCount(watcher, 0);
        } finally {
            watcher.dispose();
        }
    }

    private void awaitWatchCount(LogWatcherService watcher, int count) throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(4);
        while (watcher.watchedFileCount() != count && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertEquals(count, watcher.watchedFileCount());
    }

    @Test
    public void drainsLogMessagesInOrderAndHonorsBatchLimit() {
        ConcurrentLinkedQueue<String> messages = new ConcurrentLinkedQueue<>();
        messages.add("one");
        messages.add("two");
        messages.add("three");

        assertEquals("one\ntwo\n", LogWatcherService.drainMessages(messages, 2));
        assertEquals("three\n", LogWatcherService.drainMessages(messages, 2));
    }

    @Test
    public void boundsPendingLogBufferWhenPausedAndReportsOmittedLineCountOnDrain() {
        LogWatcherService watcher = new LogWatcherService();
        try {
            watcher.setPaused(true);
            int total = LogWatcherService.MAX_PENDING_LINES + 250;
            for (int i = 0; i < total; i++) {
                watcher.appendLog("line-" + i);
            }
            assertEquals(LogWatcherService.MAX_PENDING_LINES, watcher.pendingLineCount());
            assertEquals(250L, watcher.droppedLineCount());

            watcher.setPaused(false);
            String firstBatch = watcher.drainBufferedBatch(3);
            org.junit.Assert.assertTrue(firstBatch.startsWith("[提示] 暂停或高吞吐期间已省略 250 行旧日志\n"));
            org.junit.Assert.assertTrue(firstBatch.contains("line-250\nline-251\nline-252\n"));
            assertEquals(0L, watcher.droppedLineCount());
        } finally {
            watcher.dispose();
        }
    }

    @Test
    public void watchesAllUtf8YmsLogFilesAndCanSwitchBackToNcHomeMode() throws Exception {
        Path ymsLogs = temporaryFolder.newFolder("yms-logs").toPath();
        Path ncLogs = temporaryFolder.newFolder("nc-logs").toPath();
        LogWatcherService watcher = new LogWatcherService();
        try {
            Files.writeString(ymsLogs.resolve("yms.log"), "YMS 容器启动完成\n", StandardCharsets.UTF_8);
            Files.writeString(ymsLogs.resolve("remote-service-trace.log"), "RPC 调用耗时 12ms\n", StandardCharsets.UTF_8);
            Files.writeString(ymsLogs.resolve("ignored.txt"), "not a log\n", StandardCharsets.UTF_8);

            watcher.restartWatching(ymsLogs, LogWatcherService.YMS_LOG_CHARSET, LogWatcherService.YMS_LOG_FILE_FILTER);
            awaitWatchCount(watcher, 2);
            assertEquals(StandardCharsets.UTF_8, watcher.logCharset());

            Files.writeString(ncLogs.resolve("nc-log.log"), "NC 启动\n", Charset.forName("GB2312"));
            Files.writeString(ncLogs.resolve("other.log"), "忽略\n", Charset.forName("GB2312"));
            watcher.restartWatching(ncLogs);
            awaitWatchCount(watcher, 1);
            assertEquals(Charset.forName("GB2312"), watcher.logCharset());
        } finally {
            watcher.dispose();
        }
    }

    @Test
    public void readsRotatedLogFromBeginningEvenWhenNewFileExceedsOldOffset() throws Exception {
        Path logsDir = temporaryFolder.newFolder("rotate-logs").toPath();
        Path logFile = logsDir.resolve("yms.log");
        Files.writeString(logFile, "initial-short\n", StandardCharsets.UTF_8);

        LogWatcherService watcher = new LogWatcherService();
        try {
            watcher.setPaused(true);
            watcher.restartWatching(logsDir, LogWatcherService.YMS_LOG_CHARSET, LogWatcherService.YMS_LOG_FILE_FILTER);
            awaitWatchCount(watcher, 1);
            // Drain the "Watching log file: ..." banner
            watcher.setPaused(false);
            watcher.drainBufferedBatch(50);
            watcher.setPaused(true);

            // Append first batch so offset advances
            Files.writeString(logFile, "initial-short\nold-line-2\n", StandardCharsets.UTF_8);
            watcher.pollSingleFileForTest(logFile, StandardCharsets.UTF_8);
            watcher.setPaused(false);
            String beforeRotate = watcher.drainBufferedBatch(50);
            org.junit.Assert.assertTrue(beforeRotate.contains("old-line-2"));
            watcher.setPaused(true);

            // Rotate by replacing with a brand-new file (distinct inode) that is LARGER than the old offset!
            Path rotatedBackup = logsDir.resolve("yms.log.1");
            Files.move(logFile, rotatedBackup);
            Path newTemp = logsDir.resolve("yms.log.new");
            Files.writeString(
                    newTemp,
                    "NEW-FILE-FIRST-LINE\nnew-file-second-line-padding-exceeding-previous-offset-1234567890\n",
                    StandardCharsets.UTF_8
            );
            Files.move(newTemp, logFile);

            watcher.pollSingleFileForTest(logFile, StandardCharsets.UTF_8);
            watcher.setPaused(false);
            String afterRotate = watcher.drainBufferedBatch(50);
            org.junit.Assert.assertTrue(
                    "First line of rotated log must not be skipped: " + afterRotate,
                    afterRotate.contains("NEW-FILE-FIRST-LINE")
            );
        } finally {
            watcher.dispose();
        }
    }

    @Test
    public void capsOversizedSingleLineWithoutNewlineAndResumesOnNextLine() throws Exception {
        Path logsDir = temporaryFolder.newFolder("huge-line-logs").toPath();
        Path logFile = logsDir.resolve("yms.log");
        Files.writeString(logFile, "", StandardCharsets.UTF_8);

        LogWatcherService watcher = new LogWatcherService();
        try {
            watcher.setPaused(true);
            watcher.restartWatching(logsDir, LogWatcherService.YMS_LOG_CHARSET, LogWatcherService.YMS_LOG_FILE_FILTER);
            awaitWatchCount(watcher, 1);
            watcher.setPaused(false);
            watcher.drainBufferedBatch(50);
            watcher.setPaused(true);

            // Write a 600 KB single line with NO newline followed by a newline and a normal recovery line
            int hugeBytes = LogWatcherService.MAX_SINGLE_LINE_BYTES * 2 + 40_000;
            String hugeLineAndNext = "HUGE_START_" + "A".repeat(hugeBytes) + "\nNORMAL_AFTER_HUGE\n";
            Files.writeString(logFile, hugeLineAndNext, StandardCharsets.UTF_8);

            watcher.pollSingleFileForTest(logFile, StandardCharsets.UTF_8);
            watcher.setPaused(false);
            String drained = watcher.drainBufferedBatch(50);

            org.junit.Assert.assertTrue(drained.contains("HUGE_START_"));
            org.junit.Assert.assertTrue(drained.contains("[单行超长已截断]"));
            org.junit.Assert.assertTrue(
                    "Subsequent line after newline must be parsed cleanly",
                    drained.contains("NORMAL_AFTER_HUGE")
            );
            org.junit.Assert.assertTrue(
                    "Truncated output must stay bounded well below raw oversized line",
                    drained.length() < LogWatcherService.MAX_SINGLE_LINE_BYTES + 1024
            );
        } finally {
            watcher.dispose();
        }
    }

    @Test
    public void boundsTotalPendingAndDrainBatchCharacterMemoryWhenPausedWithLargeLines() {
        LogWatcherService watcher = new LogWatcherService();
        try {
            watcher.setPaused(true);
            String largeLine = "L".repeat(200 * 1024);
            // Push 120 lines x 200 KiB (~24 MiB total, well under 5,000 line cap, exceeding 8 MiB char budget)
            for (int i = 0; i < 120; i++) {
                watcher.appendLog(i + ":" + largeLine);
            }
            org.junit.Assert.assertTrue(
                    "Total queued characters must stay bounded by MAX_PENDING_CHARS",
                    watcher.pendingCharCount() <= LogWatcherService.MAX_PENDING_CHARS
            );
            org.junit.Assert.assertTrue("Excess large lines must be evicted and counted", watcher.droppedLineCount() > 0);

            watcher.setPaused(false);
            String batch = watcher.drainBufferedBatch(500);
            org.junit.Assert.assertTrue(
                    "Single UI flush batch must stay bounded near MAX_DRAIN_BATCH_CHARS",
                    batch.length() <= LogWatcherService.MAX_DRAIN_BATCH_CHARS + 1024
            );
        } finally {
            watcher.dispose();
        }
    }

    @Test
    public void boundsInFlightUiFlushTasksWhenEdtIsBlockedAndPreventsPlaybackToSwitchedConsole() {
        LogWatcherService watcher = new LogWatcherService();
        try {
            java.util.List<String> printedToA = new java.util.ArrayList<>();
            java.util.List<String> printedToB = new java.util.ArrayList<>();
            com.intellij.execution.ui.ConsoleView consoleA = createRecordingConsole(printedToA);
            com.intellij.execution.ui.ConsoleView consoleB = createRecordingConsole(printedToB);

            java.util.List<Runnable> queuedUiTasks = new java.util.ArrayList<>();
            watcher.setUiFlushDispatcherForTest(task -> {
                queuedUiTasks.add(task);
                return true;
            });
            watcher.setConsoleView(consoleA);

            int total = LogWatcherService.MAX_PENDING_LINES + 300;
            for (int i = 0; i < total; i++) {
                watcher.appendLog("burst-" + i);
            }
            // Simulate 20 timer ticks firing while EDT is blocked
            for (int tick = 0; tick < 20; tick++) {
                watcher.flushPendingOutputForTest();
            }

            assertEquals("At most 1 pending UI flush runnable may be queued while EDT is blocked", 1, queuedUiTasks.size());
            org.junit.Assert.assertTrue(watcher.hasScheduledUiFlush());
            assertEquals("Queue must stay bounded without draining into unbounded UI closures",
                    LogWatcherService.MAX_PENDING_LINES, watcher.pendingLineCount());
            assertEquals(300L, watcher.droppedLineCount());

            // Switch console BEFORE the blocked UI task runs -> stale task must NOT print to old consoleA
            watcher.setConsoleView(consoleB);
            queuedUiTasks.remove(0).run();
            assertEquals("Old consoleA must not receive output after console switch", 0, printedToA.size());
            assertEquals(0, printedToB.size());
            org.junit.Assert.assertFalse("flushScheduled flag must be released after stale task finishes",
                    watcher.hasScheduledUiFlush());

            // Next flush targets active consoleB and delivers bounded batch with dropped-line notice
            watcher.flushPendingOutputForTest();
            assertEquals(1, queuedUiTasks.size());
            queuedUiTasks.remove(0).run();
            assertEquals(1, printedToB.size());
            org.junit.Assert.assertTrue(printedToB.get(0).contains("已省略 300 行旧日志"));
            org.junit.Assert.assertFalse(watcher.hasScheduledUiFlush());
        } finally {
            watcher.dispose();
        }
    }

    @Test
    public void evictsDeletedLogPathsAndStillReadsRecreatedSameNameLogFromBeginning() throws Exception {
        Path root = temporaryFolder.newFolder("evict-deleted-logs").toPath();
        LogWatcherService watcher = new LogWatcherService();
        try {
            for (int i = 0; i < 8; i++) {
                Files.writeString(root.resolve(i + ".log"), "row\n", StandardCharsets.UTF_8);
            }
            watcher.restartWatching(root, StandardCharsets.UTF_8, f -> true);
            awaitWatchCount(watcher, 8);

            // Delete all 8 old log files and add 1 live log file
            for (int i = 0; i < 8; i++) {
                Files.delete(root.resolve(i + ".log"));
            }
            Files.writeString(root.resolve("live.log"), "live-line\n", StandardCharsets.UTF_8);

            long deadline = System.currentTimeMillis() + 5000L;
            while (watcher.watchedFileCount() != 1 && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertEquals("Deleted log paths must be evicted after consecutive missing polls", 1, watcher.watchedFileCount());

            // Recreate a previously deleted log filename (0.log) -> must be read from offset 0!
            watcher.setPaused(true);
            watcher.drainBufferedBatch(100);
            Files.writeString(root.resolve("0.log"), "recreated-first-line\n", StandardCharsets.UTF_8);
            awaitWatchCount(watcher, 2);

            long readDeadline = System.currentTimeMillis() + 3000L;
            String collected = "";
            while (System.currentTimeMillis() < readDeadline) {
                watcher.setPaused(false);
                collected += watcher.drainBufferedBatch(100);
                if (collected.contains("recreated-first-line")) {
                    break;
                }
                Thread.sleep(50);
            }
            org.junit.Assert.assertTrue(
                    "Recreated log file with same name must be read from the beginning: " + collected,
                    collected.contains("recreated-first-line")
            );
        } finally {
            watcher.dispose();
        }
    }

    private static com.intellij.execution.ui.ConsoleView createRecordingConsole(java.util.List<String> sink) {
        return (com.intellij.execution.ui.ConsoleView) java.lang.reflect.Proxy.newProxyInstance(
                LogWatcherServiceTest.class.getClassLoader(),
                new Class[]{com.intellij.execution.ui.ConsoleView.class},
                (proxy, method, args) -> {
                    if ("print".equals(method.getName()) && args != null && args.length >= 1 && args[0] instanceof String s) {
                        sink.add(s);
                    }
                    if (method.getReturnType() == boolean.class) return false;
                    if (method.getReturnType() == int.class) return 0;
                    return null;
                }
        );
    }
}
