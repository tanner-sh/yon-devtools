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
}
