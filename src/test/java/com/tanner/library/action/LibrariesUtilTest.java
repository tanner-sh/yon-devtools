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

    @Test
    public void preservesConflictingHotwebClassesAndExtendResourcesOutsideClasspath() throws Exception {
        Path home = temporaryFolder.newFolder("uap-home").toPath();
        Path external = java.nio.file.Files.createDirectories(home.resolve("external"));
        java.nio.file.Files.createDirectories(external.resolve("lib"));
        Path externalClasses = java.nio.file.Files.createDirectories(external.resolve("classes"));

        Path nccloudLib = java.nio.file.Files.createDirectories(home.resolve("hotwebs/nccloud/WEB-INF/lib"));
        Path nccloudClasses = java.nio.file.Files.createDirectories(home.resolve("hotwebs/nccloud/WEB-INF/classes/sample"));
        Path fbipLib = java.nio.file.Files.createDirectories(home.resolve("hotwebs/fbip/WEB-INF/lib"));
        Path fbipClasses = java.nio.file.Files.createDirectories(home.resolve("hotwebs/fbip/WEB-INF/classes/sample"));

        // Different loose class contents in nccloud vs fbip
        java.nio.file.Files.writeString(nccloudClasses.resolve("Demo.class"), "nccloud-demo-bytes", java.nio.charset.StandardCharsets.UTF_8);
        java.nio.file.Files.writeString(fbipClasses.resolve("Demo.class"), "fbip-demo-bytes", java.nio.charset.StandardCharsets.UTF_8);
        // Identical loose class across both apps -> deduplicated without creating backup
        java.nio.file.Files.writeString(nccloudClasses.resolve("Same.class"), "same-bytes", java.nio.charset.StandardCharsets.UTF_8);
        java.nio.file.Files.writeString(fbipClasses.resolve("Same.class"), "same-bytes", java.nio.charset.StandardCharsets.UTF_8);

        // Pre-existing extend XML that conflicts with an entry inside nccloud JAR
        Path existingExtendXml = home.resolve("hotwebs/nccloud/WEB-INF/extend/yyconfig/modules/demo/action.xml");
        java.nio.file.Files.createDirectories(existingExtendXml.getParent());
        java.nio.file.Files.writeString(existingExtendXml, "<old-extend/>", java.nio.charset.StandardCharsets.UTF_8);

        Path jarWithXml = nccloudLib.resolve("demo.jar");
        try (java.util.jar.JarOutputStream jos = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(jarWithXml))) {
            jos.putNextEntry(new java.util.jar.JarEntry("yyconfig/modules/demo/action.xml"));
            jos.write("<new-extend/>".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        // Valid empty JAR in fbip/WEB-INF/lib so fbip lib + classes migration runs cleanly
        try (java.util.jar.JarOutputStream jos = new java.util.jar.JarOutputStream(
                java.nio.file.Files.newOutputStream(fbipLib.resolve("marker.jar")))) {
            jos.putNextEntry(new java.util.jar.JarEntry("META-INF/MANIFEST.MF"));
            jos.write("Manifest-Version: 1.0\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            jos.closeEntry();
        }

        java.util.List<LibrariesUtil.ConflictRecord> conflicts = LibrariesUtil.migrateHotwebsSafely(
                home,
                external,
                java.util.List.of("nccloud", "fbip")
        );

        assertEquals("fbip-demo-bytes", java.nio.file.Files.readString(externalClasses.resolve("sample/Demo.class"), java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("same-bytes", java.nio.file.Files.readString(externalClasses.resolve("sample/Same.class"), java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("<new-extend/>", java.nio.file.Files.readString(existingExtendXml, java.nio.charset.StandardCharsets.UTF_8));
        org.junit.Assert.assertFalse("Source nccloud Demo.class moved", java.nio.file.Files.exists(nccloudClasses.resolve("Demo.class")));
        org.junit.Assert.assertFalse("Source fbip Demo.class moved", java.nio.file.Files.exists(fbipClasses.resolve("Demo.class")));

        // Verify both displaced class and displaced extend XML are backed up OUTSIDE external/classes and WEB-INF/extend
        LibrariesUtil.ConflictRecord classConflict = conflicts.stream()
                .filter(c -> "classes".equals(c.getKind()) && "sample/Demo.class".equals(c.getRelativePath()))
                .findFirst()
                .orElseThrow();
        org.junit.Assert.assertFalse("Class backup must live outside external/classes",
                classConflict.getBackupPath().startsWith(externalClasses));
        assertEquals("nccloud-demo-bytes", java.nio.file.Files.readString(classConflict.getBackupPath(), java.nio.charset.StandardCharsets.UTF_8));

        LibrariesUtil.ConflictRecord extendConflict = conflicts.stream()
                .filter(c -> "extend".equals(c.getKind()))
                .findFirst()
                .orElseThrow();
        org.junit.Assert.assertFalse("Extend backup must live outside WEB-INF/extend",
                extendConflict.getBackupPath().startsWith(home.resolve("hotwebs/nccloud/WEB-INF/extend")));
        assertEquals("<old-extend/>", java.nio.file.Files.readString(extendConflict.getBackupPath(), java.nio.charset.StandardCharsets.UTF_8));

        Path manifestLog = external.resolve(LibrariesUtil.CONFLICT_BACKUP_DIR_NAME).resolve("conflict-manifest.log");
        assertTrue("Conflict manifest log should be recorded", java.nio.file.Files.isRegularFile(manifestLog));
        String manifestText = java.nio.file.Files.readString(manifestLog, java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(manifestText.contains("sample/Demo.class"));
        assertTrue(manifestText.contains("yyconfig/modules/demo/action.xml"));
    }

    @Test
    public void migratesClassesWithoutWebInfLibAndThrowsBusinessExceptionWhenTargetPathIsBlocked() throws Exception {
        // R7a: WEB-INF/classes present while WEB-INF/lib is missing -> classes MUST still be migrated
        Path homeNoLib = temporaryFolder.newFolder("uap-home-no-lib").toPath();
        Path externalNoLib = java.nio.file.Files.createDirectories(homeNoLib.resolve("external"));
        Path srcClass = homeNoLib.resolve("hotwebs/nccloud/WEB-INF/classes/demo/OnlyClass.class");
        java.nio.file.Files.createDirectories(srcClass.getParent());
        java.nio.file.Files.writeString(srcClass, "only-class-bytes", java.nio.charset.StandardCharsets.UTF_8);

        LibrariesUtil.migrateHotwebsSafely(homeNoLib, externalNoLib, java.util.List.of("nccloud"));
        assertEquals(
                "only-class-bytes",
                java.nio.file.Files.readString(externalNoLib.resolve("classes/demo/OnlyClass.class"), java.nio.charset.StandardCharsets.UTF_8)
        );
        org.junit.Assert.assertFalse(java.nio.file.Files.exists(srcClass));

        // R7b: Target parent path blocked by a regular file -> MUST throw BusinessException (never report success!)
        Path homeBlocked = temporaryFolder.newFolder("uap-home-blocked").toPath();
        Path externalBlocked = java.nio.file.Files.createDirectories(homeBlocked.resolve("external"));
        Path extClasses = java.nio.file.Files.createDirectories(externalBlocked.resolve("classes"));
        java.nio.file.Files.writeString(extClasses.resolve("demo"), "regular-file-blocker", java.nio.charset.StandardCharsets.UTF_8);

        Path blockedSrc = homeBlocked.resolve("hotwebs/fbip/WEB-INF/classes/demo/Action.class");
        java.nio.file.Files.createDirectories(blockedSrc.getParent());
        java.nio.file.Files.writeString(blockedSrc, "action-bytes", java.nio.charset.StandardCharsets.UTF_8);

        try {
            LibrariesUtil.migrateHotwebsSafely(homeBlocked, externalBlocked, java.util.List.of("fbip"));
            fail("Expected BusinessException when external/classes/demo is blocked by a regular file");
        } catch (com.tanner.base.BusinessException expected) {
            assertTrue(expected.getMessage().contains("迁移未完成"));
            assertTrue(expected.getMessage().contains("demo"));
        }
        assertTrue("Source class must remain intact when migration fails", java.nio.file.Files.isRegularFile(blockedSrc));
    }
}
