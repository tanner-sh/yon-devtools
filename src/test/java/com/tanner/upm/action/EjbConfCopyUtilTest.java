package com.tanner.upm.action;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class EjbConfCopyUtilTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void copiesOnlyUpmAndRestFilesFromMetaInf() throws Exception {
        File source = temporaryFolder.newFolder("source");
        File metaInf = new File(source, "META-INF");
        assertTrue(metaInf.mkdirs());
        Files.writeString(new File(metaInf, "demo.upm").toPath(), "upm");
        Files.writeString(new File(metaInf, "demo.rest").toPath(), "rest");
        Files.writeString(new File(source, "ignored.upm").toPath(), "ignored");
        File home = temporaryFolder.newFolder("home");

        int copied = new EjbConfCopyUtil().copy(
                home.getPath(), "demo-module", source.getPath(), null);

        assertEquals(2, copied);
        assertTrue(new File(home, "modules/demo-module/META-INF/demo.upm").isFile());
        assertTrue(new File(home, "modules/demo-module/META-INF/demo.rest").isFile());
    }

    @Test
    public void rejectsModulePathTraversal() throws Exception {
        File source = temporaryFolder.newFolder("source-invalid");
        File home = temporaryFolder.newFolder("home-invalid");
        try {
            new EjbConfCopyUtil().copy(home.getPath(), "../outside", source.getPath(), null);
            fail("Path traversal should fail");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("非法 NC 模块名称"));
        }
    }

    @Test
    public void rejectsConflictingSameNameUpmWithoutOverwritingExistingTarget() throws Exception {
        File source = temporaryFolder.newFolder("source-conflict");
        File metaA = new File(source, "compA/META-INF");
        File metaB = new File(source, "compB/META-INF");
        assertTrue(metaA.mkdirs());
        assertTrue(metaB.mkdirs());
        Files.writeString(new File(metaA, "orders.upm").toPath(), "<module name=\"A\"/>");
        Files.writeString(new File(metaB, "orders.upm").toPath(), "<module name=\"B\"/>");

        File home = temporaryFolder.newFolder("home-conflict");
        File existingMeta = new File(home, "modules/demo-module/META-INF");
        assertTrue(existingMeta.mkdirs());
        File existingTarget = new File(existingMeta, "orders.upm");
        Files.writeString(existingTarget.toPath(), "<module name=\"EXISTING\"/>");

        try {
            new EjbConfCopyUtil().copy(home.getPath(), "demo-module", source.getPath(), null);
            fail("Expected IOException on conflicting same-name UPM files");
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("orders.upm"));
            assertTrue(expected.getMessage().contains("compA"));
            assertTrue(expected.getMessage().contains("compB"));
        }
        assertEquals("<module name=\"EXISTING\"/>", Files.readString(existingTarget.toPath()));
    }

    @Test
    public void deduplicatesIdenticalSameNameUpmAndCountsUniqueOutputs() throws Exception {
        File source = temporaryFolder.newFolder("source-dedup");
        File metaA = new File(source, "compA/META-INF");
        File metaB = new File(source, "compB/META-INF");
        assertTrue(metaA.mkdirs());
        assertTrue(metaB.mkdirs());
        Files.writeString(new File(metaA, "orders.upm").toPath(), "<module name=\"SAME\"/>");
        Files.writeString(new File(metaB, "orders.upm").toPath(), "<module name=\"SAME\"/>");

        File home = temporaryFolder.newFolder("home-dedup");
        int copied = new EjbConfCopyUtil().copy(home.getPath(), "demo-module", source.getPath(), null);
        assertEquals(1, copied);
        assertEquals("<module name=\"SAME\"/>",
                Files.readString(new File(home, "modules/demo-module/META-INF/orders.upm").toPath()));
    }

    @Test
    public void rejectsCaseInsensitiveConflictingUpmAndDeduplicatesIdenticalCaseVariants() throws Exception {
        File source = temporaryFolder.newFolder("source-case-conflict");
        File metaA = new File(source, "compA/META-INF");
        File metaB = new File(source, "compB/META-INF");
        assertTrue(metaA.mkdirs());
        assertTrue(metaB.mkdirs());
        Files.writeString(new File(metaA, "Orders.upm").toPath(), "<module name=\"A\"/>");
        Files.writeString(new File(metaB, "orders.upm").toPath(), "<module name=\"B\"/>");

        File home = temporaryFolder.newFolder("home-case-conflict");
        try {
            new EjbConfCopyUtil().copy(home.getPath(), "demo-module", source.getPath(), null);
            fail("Expected IOException on case-only conflicting UPM filenames");
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("大小写冲突"));
            assertTrue(expected.getMessage().contains("compA"));
            assertTrue(expected.getMessage().contains("compB"));
        }

        // Identical content differing only by case deduplicates cleanly to 1 output
        Files.writeString(new File(metaB, "orders.upm").toPath(), "<module name=\"A\"/>");
        int copied = new EjbConfCopyUtil().copy(home.getPath(), "demo-module", source.getPath(), null);
        assertEquals(1, copied);
    }
}
