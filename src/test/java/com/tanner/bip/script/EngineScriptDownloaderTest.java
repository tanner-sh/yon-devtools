package com.tanner.bip.script;

import com.tanner.base.BusinessException;
import com.tanner.bip.client.BipHttpClient;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class EngineScriptDownloaderTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void detectsPkgCodeFromRootOrChildYonbuilderJson() throws Exception {
        Path root = tempFolder.newFolder("ws").toPath();
        Path sub = Files.createDirectories(root.resolve("be-app"));
        Files.writeString(sub.resolve("yonbuilder.json"),
                "{\"code\":\"fallback-code\",\"pkgCode\":\"yonbip-fi-voucher\"}",
                StandardCharsets.UTF_8);

        assertEquals("yonbip-fi-voucher", EngineScriptDownloader.detectProjectCode(root));

        Files.writeString(root.resolve("yonbuilder.json"),
                "{\"code\":\"root-only-code\"}",
                StandardCharsets.UTF_8);
        assertEquals("root-only-code", EngineScriptDownloader.detectProjectCode(root));
    }

    @Test
    public void buildsEngineScriptDownloadUrlProperly() {
        String url = EngineScriptDownloader.buildDownloadUrl(
                "https://c2.yonyoucloud.com/workbench/",
                "yonbip-fi-voucher"
        );
        assertEquals(
                "https://c2.yonyoucloud.com/iuap-apcom-migration/project/git_upload/yds/download?projectCode=yonbip-fi-voucher",
                url
        );
    }

    @Test
    public void sniffsJsonErrorPayloadInsteadOfExtractingCorruptZip() {
        byte[] jsonErr = "{\"code\":\"500\",\"message\":\"工程编码不存在或无权限\"}".getBytes(StandardCharsets.UTF_8);
        BipHttpClient.BinaryResponse response =
                new BipHttpClient.BinaryResponse(200, "application/json", jsonErr);
        try {
            EngineScriptDownloader.validateZipResponseOrThrow(response);
            fail("Expected BusinessException when platform returns JSON error instead of ZIP");
        } catch (BusinessException ex) {
            assertTrue(ex.getMessage().contains("工程编码不存在或无权限"));
        }
    }

    @Test
    public void extractsValidZipAndBlocksZipSlipTraversal() throws Exception {
        byte[] validZip = createZip(
                "db/mysql/001_init.sql", "CREATE TABLE demo(id INT);",
                "metadata/app.json", "{\"ok\":true}"
        );
        assertTrue(EngineScriptDownloader.isZipBytes(validZip));

        Path outDir = tempFolder.newFolder("extracted").toPath();
        int count = EngineScriptDownloader.extractZipSafely(validZip, outDir);
        assertEquals(2, count);
        assertEquals("CREATE TABLE demo(id INT);",
                Files.readString(outDir.resolve("db/mysql/001_init.sql"), StandardCharsets.UTF_8));

        byte[] maliciousZip = createZip("../../outside_evil.sql", "DROP DATABASE prod;");
        Path safeTarget = tempFolder.newFolder("safe-box").toPath();
        try {
            EngineScriptDownloader.extractZipSafely(maliciousZip, safeTarget);
            fail("Expected BusinessException on Zip-Slip entry");
        } catch (BusinessException ex) {
            assertTrue(ex.getMessage().contains("路径穿越"));
            assertFalse(Files.exists(safeTarget.resolve("../../outside_evil.sql").normalize()));
        }
    }

    private byte[] createZip(String... pathAndContentPairs) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            for (int i = 0; i < pathAndContentPairs.length; i += 2) {
                zos.putNextEntry(new ZipEntry(pathAndContentPairs[i]));
                zos.write(pathAndContentPairs[i + 1].getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }
}
