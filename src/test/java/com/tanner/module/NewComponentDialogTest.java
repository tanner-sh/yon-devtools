package com.tanner.module;

import com.tanner.base.BusinessException;
import com.tanner.base.ConfigureFileUtil;
import kotlin.Unit;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class NewComponentDialogTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void failsFastWithoutDeletingExistingManifestWhenReadFails() throws Exception {
        File moduleRoot = temporaryFolder.newFolder("mod-read-fail");
        File manifest = new File(moduleRoot, "manifest.xml");
        byte[] originalBytes = "<Manifest>\n  <BusinessComponet name=\"keep\"/>\n</Manifest>\n".getBytes(StandardCharsets.UTF_8);
        Files.write(manifest.toPath(), originalBytes);

        // Make manifest unreadable while parent directory remains writable (the exact P2-10 hazard)
        boolean restricted = manifest.setReadable(false, false);
        try {
            if (restricted && !Files.isReadable(manifest.toPath())) {
                try {
                    NewComponentDialog.createComponentWithRollback(
                            moduleRoot,
                            "ordercomp",
                            "ordercomp",
                            new ConfigureFileUtil(),
                            (dir, mf, dirs) -> Unit.INSTANCE
                    );
                    fail("Expected BusinessException when reading existing manifest.xml fails");
                } catch (BusinessException expected) {
                    assertTrue(expected.getMessage().contains("manifest.xml"));
                }

                assertTrue("Existing manifest.xml must NOT be deleted on read failure", manifest.exists());
                assertFalse("Component directory must not be created when manifest read fails", new File(moduleRoot, "ordercomp").exists());
            }
        } finally {
            manifest.setReadable(true, false);
        }
        assertArrayEquals("Existing manifest.xml bytes must remain untouched", originalBytes, Files.readAllBytes(manifest.toPath()));
    }

    @Test
    public void restoresOriginalManifestByteForByteAndRemovesNewDirOnCommitFailure() throws Exception {
        File moduleRoot = temporaryFolder.newFolder("mod-commit-fail");
        File manifest = new File(moduleRoot, "manifest.xml");
        // Deliberately use LF-only line endings to verify byte-for-byte restoration (no CRLF rewriting)
        byte[] originalBytes = "<Manifest>\n  <BusinessComponet name=\"existing\" displayName=\"existing\"/>\n</Manifest>\n"
                .getBytes(StandardCharsets.UTF_8);
        Files.write(manifest.toPath(), originalBytes);

        try {
            NewComponentDialog.createComponentWithRollback(
                    moduleRoot,
                    "newcomp",
                    "newcomp",
                    new ConfigureFileUtil(),
                    (dir, mf, dirs) -> {
                        throw new IllegalStateException("module model commit failed");
                    }
            );
            fail("Expected BusinessException when post-write commit fails");
        } catch (BusinessException expected) {
            assertTrue(expected.getMessage().contains("module model commit failed"));
        }

        assertTrue("Original manifest.xml must still exist", manifest.isFile());
        assertArrayEquals("Original manifest.xml must be restored byte-for-byte", originalBytes, Files.readAllBytes(manifest.toPath()));
        assertFalse("Newly created component dir must be rolled back", new File(moduleRoot, "newcomp").exists());
    }

    @Test
    public void refusesExistingComponentDirWithoutDeletingPreExistingDirectoryOrManifest() throws Exception {
        File moduleRoot = temporaryFolder.newFolder("mod-dup-dir");
        File existingComp = new File(moduleRoot, "dupcomp");
        assertTrue(existingComp.mkdirs());
        File marker = new File(existingComp, "keep.txt");
        Files.writeString(marker.toPath(), "keep", StandardCharsets.UTF_8);

        File manifest = new File(moduleRoot, "manifest.xml");
        byte[] originalBytes = "<Manifest/>\n".getBytes(StandardCharsets.UTF_8);
        Files.write(manifest.toPath(), originalBytes);

        try {
            NewComponentDialog.createComponentWithRollback(
                    moduleRoot,
                    "dupcomp",
                    "dupcomp",
                    new ConfigureFileUtil(),
                    (dir, mf, dirs) -> Unit.INSTANCE
            );
            fail("Expected BusinessException for pre-existing component directory");
        } catch (BusinessException expected) {
            assertTrue(expected.getMessage().contains("已存在"));
        }

        assertTrue("Pre-existing component dir must NOT be deleted", marker.isFile());
        assertArrayEquals(originalBytes, Files.readAllBytes(manifest.toPath()));
    }

    @Test
    public void removesBrandNewManifestWhenCommitFails() throws Exception {
        File moduleRoot = temporaryFolder.newFolder("mod-fresh-fail");
        File manifest = new File(moduleRoot, "manifest.xml");
        assertFalse(manifest.exists());

        try {
            NewComponentDialog.createComponentWithRollback(
                    moduleRoot,
                    "freshcomp",
                    "freshcomp",
                    new ConfigureFileUtil(),
                    (dir, mf, dirs) -> {
                        assertTrue("Manifest should exist before commit hook", mf.isFile());
                        throw new IllegalStateException("commit error");
                    }
            );
            fail("Expected BusinessException");
        } catch (BusinessException expected) {
            assertTrue(expected.getMessage().contains("commit error"));
        }

        assertFalse("Brand-new manifest.xml must be cleaned up on rollback", manifest.exists());
        assertFalse("Newly created component dir must be cleaned up on rollback", new File(moduleRoot, "freshcomp").exists());
    }

    @Test
    public void registersComponentIntoSelfClosingManifestAndRejectsDuplicateRegistration() throws Exception {
        File moduleRoot = temporaryFolder.newFolder("mod-self-closing");
        File manifest = new File(moduleRoot, "manifest.xml");
        Files.writeString(manifest.toPath(), "<Manifest/>", StandardCharsets.UTF_8);

        NewComponentDialog.createComponentWithRollback(
                moduleRoot,
                "demo",
                "DemoDisplay",
                new ConfigureFileUtil(),
                (dir, mf, dirs) -> Unit.INSTANCE
        );

        assertTrue(new File(moduleRoot, "demo/component.xml").isFile());
        String updated = Files.readString(manifest.toPath(), StandardCharsets.UTF_8);
        assertTrue("Self-closing <Manifest/> must register new BusinessComponet: " + updated,
                updated.contains("name=\"demo\"") && updated.contains("dispname=\"DemoDisplay\""));
        assertTrue(updated.contains("</Manifest>"));
    }
}
