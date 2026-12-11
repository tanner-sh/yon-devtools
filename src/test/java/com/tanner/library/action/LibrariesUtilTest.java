package com.tanner.library.action;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class LibrariesUtilTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void confinesExtractedJarEntriesToOutputRoot() throws Exception {
        Path root = temporaryFolder.newFolder("extend").toPath();
        assertEquals(root.resolve("yyconfig/demo.xml").toAbsolutePath().normalize(),
                LibrariesUtil.resolveExtractionTarget(root, "yyconfig/demo.xml"));

        try {
            LibrariesUtil.resolveExtractionTarget(root,
                    "yyconfig/../../../../outside.xml");
            fail("Path traversal should be rejected");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("越出目标目录"));
        }
    }

    @Test
    public void movesHotwebJarsSafelyAndBacksUpConflictingSameNameJarsInsteadOfSilentDataLoss() throws Exception {
        Path externalLib = temporaryFolder.newFolder("external-lib").toPath();
        Path nccloudLib = temporaryFolder.newFolder("nccloud-lib").toPath();
        Path ncchrLib = temporaryFolder.newFolder("ncchr-lib").toPath();
        Path fbipLib = temporaryFolder.newFolder("fbip-lib").toPath();

        // 1. Initial move from nccloud -> external/lib
        Path jarV1 = java.nio.file.Files.writeString(
                nccloudLib.resolve("shared-sdk.jar"),
                "jar-bytes-v1-from-nccloud",
                java.nio.charset.StandardCharsets.UTF_8
        );
        Path target = LibrariesUtil.moveHotwebArtifactSafely(jarV1, externalLib, "nccloud");
        assertEquals(externalLib.resolve("shared-sdk.jar").toAbsolutePath().normalize(), target);
        org.junit.Assert.assertFalse("Source JAR moved out of WEB-INF/lib", java.nio.file.Files.exists(jarV1));
        assertEquals("jar-bytes-v1-from-nccloud", java.nio.file.Files.readString(target, java.nio.charset.StandardCharsets.UTF_8));

        // 2. Byte-identical duplicate in fbip -> deduplicated cleanly without creating a conflict backup
        Path jarIdentical = java.nio.file.Files.writeString(
                fbipLib.resolve("shared-sdk.jar"),
                "jar-bytes-v1-from-nccloud",
                java.nio.charset.StandardCharsets.UTF_8
        );
        LibrariesUtil.moveHotwebArtifactSafely(jarIdentical, externalLib, "fbip");
        org.junit.Assert.assertFalse(java.nio.file.Files.exists(jarIdentical));
        org.junit.Assert.assertFalse(java.nio.file.Files.exists(externalLib.resolve(".conflict-backup")));

        // 3. Same-name JAR with DIFFERENT content in ncchr -> previous version is preserved in .conflict-backup/
        Path jarV2 = java.nio.file.Files.writeString(
                ncchrLib.resolve("shared-sdk.jar"),
                "jar-bytes-v2-different-version-from-ncchr",
                java.nio.charset.StandardCharsets.UTF_8
        );
        LibrariesUtil.moveHotwebArtifactSafely(jarV2, externalLib, "ncchr");
        org.junit.Assert.assertFalse(java.nio.file.Files.exists(jarV2));
        assertEquals(
                "jar-bytes-v2-different-version-from-ncchr",
                java.nio.file.Files.readString(target, java.nio.charset.StandardCharsets.UTF_8)
        );
        Path backupDir = externalLib.resolve(".conflict-backup");
        assertTrue("Displaced version must be backed up in .conflict-backup", java.nio.file.Files.isDirectory(backupDir));
        java.util.List<Path> backups;
        try (var stream = java.nio.file.Files.list(backupDir)) {
            backups = stream.toList();
        }
        assertEquals(1, backups.size());
        assertEquals(
                "jar-bytes-v1-from-nccloud",
                java.nio.file.Files.readString(backups.get(0), java.nio.charset.StandardCharsets.UTF_8)
        );
    }
}
