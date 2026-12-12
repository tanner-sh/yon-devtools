package com.tanner.base;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class YonDevToolsPathsAndMigrationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void ensuresProjectWorkDirWithWildcardGitignoreIdempotently() throws Exception {
        Path ws = tempFolder.newFolder("ws").toPath();
        Path workDir = YonDevToolsPaths.ensureProjectWorkDir(ws);
        assertEquals(ws.resolve(".yon-devtools"), workDir);

        Path gitignore = workDir.resolve(".gitignore");
        assertTrue(Files.isRegularFile(gitignore));
        String content = Files.readString(gitignore, StandardCharsets.UTF_8);
        assertTrue(content.contains("*"));

        // Custom user edit to .gitignore is preserved on subsequent calls
        Files.writeString(gitignore, "*\n!keep.txt\n", StandardCharsets.UTF_8);
        YonDevToolsPaths.ensureProjectWorkDir(ws);
        assertEquals("*\n!keep.txt\n", Files.readString(gitignore, StandardCharsets.UTF_8));
    }

    @Test
    public void resolvesDefaultExportDirectoryPreferringSavedThenDesktopThenUserHome() throws Exception {
        Path fakeHome = tempFolder.newFolder("user-home").toPath();
        // When Desktop does not exist yet, falls back to user home
        assertEquals(
                fakeHome.toAbsolutePath().normalize(),
                YonDevToolsPaths.resolveDefaultExportDir(null, null, fakeHome.toString())
        );

        // When Desktop exists, defaults to ~/Desktop
        Path desktop = Files.createDirectories(fakeHome.resolve("Desktop"));
        assertEquals(
                desktop.toAbsolutePath().normalize(),
                YonDevToolsPaths.resolveDefaultExportDir("", null, fakeHome.toString())
        );

        // When a valid saved directory exists, prefers saved directory
        Path savedDir = Files.createDirectories(fakeHome.resolve("custom-exports"));
        assertEquals(
                savedDir.toAbsolutePath().normalize(),
                YonDevToolsPaths.resolveDefaultExportDir(savedDir.toString(), null, fakeHome.toString())
        );

        // File resolution defaults to ~/Desktop/<fileName>
        assertEquals(
                desktop.resolve("preset-query-result.json").toAbsolutePath().normalize(),
                YonDevToolsPaths.resolveDefaultExportFile(null, "preset-query-result.json", fakeHome.toString())
        );
    }
}
