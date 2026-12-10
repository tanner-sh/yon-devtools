package com.tanner.patcher.action;

import com.tanner.base.BusinessException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipFile;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;

public class ZipUtilTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void replacingExistingPatchRequiresApproval() throws Exception {
        Path staging = temporaryFolder.newFolder().toPath();
        Path payload = staging.resolve("original.xml");
        Files.writeString(payload, "<old/>");
        Path zip = Path.of(ZipUtil.toZip(staging.toString(), "test"));
        byte[] original = Files.readAllBytes(zip);

        Files.delete(payload);
        Files.writeString(staging.resolve("new.xml"), "<new/>");
        assertThrows(BusinessException.class, () -> ZipUtil.toZip(staging.toString(), "test"));
        assertArrayEquals(original, Files.readAllBytes(zip));

        ZipUtil.toZip(staging.toString(), "test", true);
        try (ZipFile archive = new ZipFile(zip.toFile())) {
            assertNotNull(archive.getEntry("new.xml"));
        }
    }
}
