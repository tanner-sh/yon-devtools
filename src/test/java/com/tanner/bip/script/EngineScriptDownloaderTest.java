package com.tanner.bip.script;

import com.tanner.base.BusinessException;
import com.tanner.bip.client.BipHttpClient;
import com.tanner.bip.ypr.BipSqlModuleScanner;
import com.tanner.bip.ypr.YprArtifactCollector;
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

    @Test
    public void stripsOfficialYoncodePkgScriptsWrapperDirectoryWithoutAffectingYprFolders() throws Exception {
        byte[] yoncodeWrappedZip = createZip(
                "i-fi-fi-qsjk-scripts/db/mysql/001_ddl.sql", "CREATE TABLE t_qsjk(id INT);",
                "i-fi-fi-qsjk-scripts/0270_iuap_metadata/voucher.xml", "<meta/>"
        );
        Path scriptsDir = tempFolder.newFolder("scripts").toPath();
        int count = EngineScriptDownloader.extractZipSafely(yoncodeWrappedZip, scriptsDir, "i-fi-fi-qsjk");
        assertEquals(2, count);
        assertTrue(Files.isRegularFile(scriptsDir.resolve("db/mysql/001_ddl.sql")));
        assertTrue(Files.isRegularFile(scriptsDir.resolve("0270_iuap_metadata/voucher.xml")));
        assertFalse(Files.exists(scriptsDir.resolve("i-fi-fi-qsjk-scripts")));

        // Single YPR top-level folder (e.g. 0270_iuap_metadata/) must NOT be stripped
        byte[] singleYprDirZip = createZip("0270_iuap_metadata/only_meta.xml", "<only/>");
        Path yprOut = tempFolder.newFolder("ypr-scripts").toPath();
        EngineScriptDownloader.extractZipSafely(singleYprDirZip, yprOut, "i-fi-fi-qsjk");
        assertTrue(Files.isRegularFile(yprOut.resolve("0270_iuap_metadata/only_meta.xml")));
    }

    @Test
    public void detectsExpiredHtmlLoginRedirectsAndAlignsOfficialYoncodeSqlModuleLayout() throws Exception {
        BipHttpClient.BinaryResponse htmlLoginResp = new BipHttpClient.BinaryResponse(
                200,
                "text/html;charset=UTF-8",
                "<!DOCTYPE html><html><body>CAS Login</body></html>".getBytes(StandardCharsets.UTF_8)
        );
        try {
            EngineScriptDownloader.validateZipResponseOrThrow(htmlLoginResp);
            fail("Expected expired session exception on HTML login redirect");
        } catch (BusinessException ex) {
            assertTrue(ex.getMessage().contains("yht_access_token"));
        }

        Path ws = tempFolder.newFolder("qsjk_bipv5").toPath();
        Files.writeString(
                Files.createDirectories(ws.resolve("i-fi-fi-qsjk-be")).resolve("yonbuilder.json"),
                "{\"pkgCode\":\"i-fi-fi-qsjk\"}",
                StandardCharsets.UTF_8
        );

        // Blank saved dir defaults to `<ws>/i-fi-fi-qsjk-scripts`; explicit saved dir is preserved as-is
        assertEquals(
                ws.resolve("i-fi-fi-qsjk-scripts"),
                EngineScriptDownloader.resolveInitialEngineOutputDir(ws, "i-fi-fi-qsjk", "")
        );
        assertEquals(
                ws.resolve("custom-scripts"),
                EngineScriptDownloader.resolveInitialEngineOutputDir(ws, "i-fi-fi-qsjk", ws.resolve("custom-scripts").toString())
        );

        // Real-world `db.zip` structure from `/iuap-apcom-migration/project/git_upload/yds/download`
        byte[] realPlatformEngineZip = createZip(
                "i-fi-fi-qsjk-scripts/module.xml",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><module description=\"清算\" name=\"i-fi-fi-qsjk-scripts\"><service_type>sql</service_type></module>",
                "i-fi-fi-qsjk-scripts/scripts/db/DBDescribe.xml",
                "<service><serviceName>i-fi-fi-qsjk</serviceName></service>",
                "i-fi-fi-qsjk-scripts/scripts/db/patch/rdb/V5_R0_2507/001.sql",
                "CREATE TABLE t_qsjk(id INT);",
                "i-fi-fi-qsjk-scripts/ybd-i-fi-fi-qsjk_20261211/resources/db/patch/rdb/V5_R0_2507/001.sql",
                "CREATE TABLE t_qsjk(id INT);"
        );

        Path targetModuleDir = EngineScriptDownloader.defaultEngineScriptModuleDir(ws, "i-fi-fi-qsjk");
        assertEquals(ws.resolve("i-fi-fi-qsjk-scripts"), targetModuleDir);

        // Pre-populate a stale snapshot folder and verify cleanEngineScriptDirectorySafely purges it safely
        Files.createDirectories(targetModuleDir.resolve("ybd-old-snapshot"));
        Files.writeString(targetModuleDir.resolve("ybd-old-snapshot/stale.txt"), "old", StandardCharsets.UTF_8);
        EngineScriptDownloader.cleanEngineScriptDirectorySafely(targetModuleDir, ws);
        assertFalse(Files.exists(targetModuleDir));

        // Refuses to clean workspace root or source code directories
        try {
            EngineScriptDownloader.cleanEngineScriptDirectorySafely(ws, ws);
            fail("Must refuse cleaning workspace root");
        } catch (BusinessException expected) {
            // expected
        }

        EngineScriptDownloader.extractZipSafely(realPlatformEngineZip, targetModuleDir, "i-fi-fi-qsjk");
        assertTrue(Files.isRegularFile(targetModuleDir.resolve("module.xml")));
        assertTrue(Files.isRegularFile(targetModuleDir.resolve("scripts/db/DBDescribe.xml")));
        assertTrue(Files.isRegularFile(targetModuleDir.resolve("scripts/db/patch/rdb/V5_R0_2507/001.sql")));

        // Verify YPR SQL module scanner + official `package/<module>/{module.xml, db/<module>/...}` staging
        java.util.List<BipSqlModuleScanner.SqlScriptModule> sqlMods = BipSqlModuleScanner.scanWorkspace(ws);
        assertEquals(1, sqlMods.size());
        assertEquals("i-fi-fi-qsjk-scripts", sqlMods.get(0).getModuleCode());

        Path discDir = Files.createDirectories(ws.resolve("disks/qsjk_bipv5"));
        YprArtifactCollector.stageSqlScriptModules(sqlMods, discDir);
        assertTrue(Files.isRegularFile(discDir.resolve("package/i-fi-fi-qsjk-scripts/module.xml")));
        assertTrue(Files.isRegularFile(
                discDir.resolve("package/i-fi-fi-qsjk-scripts/db/i-fi-fi-qsjk-scripts/db/DBDescribe.xml")
        ));
        assertTrue(Files.isRegularFile(
                discDir.resolve("package/i-fi-fi-qsjk-scripts/db/i-fi-fi-qsjk-scripts/db/patch/rdb/V5_R0_2507/001.sql")
        ));
        assertFalse("Snapshot ybd-* folder must not be copied into YPR disc package/",
                Files.exists(discDir.resolve("package/i-fi-fi-qsjk-scripts/ybd-i-fi-fi-qsjk_20261211")));
    }

    @Test
    public void preservesExistingScriptDirectoryWhenRedownloadedZipIsTruncatedOrCorrupt() throws Exception {
        Path ws = tempFolder.newFolder("ws-atomic-zip").toPath();
        Path existingDir = Files.createDirectories(ws.resolve("demo-scripts/scripts/db"));
        Path existingSql = Files.writeString(existingDir.resolve("keep.sql"), "SELECT 'original';", StandardCharsets.UTF_8);

        byte[] fullValidZip = createZip("demo-scripts/scripts/db/new.sql", "SELECT 'updated';");
        // Truncate the last 14 bytes so PK\x03\x04 header is still intact, but EOCD / stream is incomplete!
        byte[] truncatedZip = java.util.Arrays.copyOf(fullValidZip, fullValidZip.length - 14);
        assertTrue("Header check alone sees PK\\x03\\x04", EngineScriptDownloader.isZipBytes(truncatedZip));

        BipHttpClient.BinaryResponse truncatedResp =
                new BipHttpClient.BinaryResponse(200, "application/zip", truncatedZip);
        try {
            EngineScriptDownloader.validateZipResponseOrThrow(truncatedResp);
            fail("Truncated ZIP response must be rejected during validation");
        } catch (BusinessException expected) {
            // expected
        }

        try {
            EngineScriptDownloader.extractAndReplaceTargetSafely(
                    truncatedZip,
                    ws.resolve("demo-scripts"),
                    ws,
                    "demo",
                    true
            );
            fail("Truncated ZIP must not replace existing target directory");
        } catch (BusinessException expected) {
            assertTrue("Existing script file must survive failed redownload!", Files.isRegularFile(existingSql));
            assertEquals("SELECT 'original';", Files.readString(existingSql, StandardCharsets.UTF_8));
        }

        // Complete valid ZIP atomically swaps out old directory and installs new files
        int count = EngineScriptDownloader.extractAndReplaceTargetSafely(
                fullValidZip,
                ws.resolve("demo-scripts"),
                ws,
                "demo",
                true
        );
        assertEquals(1, count);
        assertFalse("Old file removed after atomic replacement", Files.exists(existingSql));
        assertEquals(
                "SELECT 'updated';",
                Files.readString(ws.resolve("demo-scripts/scripts/db/new.sql"), StandardCharsets.UTF_8)
        );

        // Custom *-scripts target directory name distinct from projectCode still strips matching outer wrapper on atomic extract!
        byte[] customNamedScriptsZip = createZip(
                "custom-team-scripts/module.xml", "<module name=\"custom-team-scripts\"><service_type>sql</service_type></module>",
                "custom-team-scripts/scripts/db/DBDescribe.xml", "<service/>"
        );
        Path customTarget = ws.resolve("custom-team-scripts");
        int customCount = EngineScriptDownloader.extractAndReplaceTargetSafely(
                customNamedScriptsZip,
                customTarget,
                ws,
                "totally-different-pkg",
                true
        );
        assertEquals(2, customCount);
        assertTrue("Outer custom-team-scripts/ wrapper must be stripped using logical target name",
                Files.isRegularFile(customTarget.resolve("module.xml")));
        assertTrue(Files.isRegularFile(customTarget.resolve("scripts/db/DBDescribe.xml")));
        assertFalse(Files.exists(customTarget.resolve("custom-team-scripts")));

        // Valid empty ZIP (0 files) MUST throw BusinessException and leave existing target directory intact!
        byte[] emptyValidZip = createZip();
        try {
            EngineScriptDownloader.extractAndReplaceTargetSafely(
                    emptyValidZip,
                    customTarget,
                    ws,
                    "totally-different-pkg",
                    true
            );
            fail("Empty ZIP with 0 extracted files must be rejected");
        } catch (BusinessException expected) {
            assertTrue("Existing module.xml must survive empty ZIP response!",
                    Files.isRegularFile(customTarget.resolve("module.xml")));
            assertTrue("Existing DBDescribe.xml must survive empty ZIP response!",
                    Files.isRegularFile(customTarget.resolve("scripts/db/DBDescribe.xml")));
        }
    }

    @Test
    public void rejectsDsStorePlaceholderOrEmptyScriptZipWithoutReplacingExistingScripts() throws Exception {
        Path root = tempFolder.newFolder("ds-store-scripts").toPath();
        Path target = root.resolve("scripts");
        Path existing = target.resolve("db/prior.sql");
        Files.createDirectories(existing.getParent());
        Files.writeString(existing, "select 1;", StandardCharsets.UTF_8);

        // 1. Only .DS_Store
        byte[] dsStoreOnly = createZip(".DS_Store", "mac-junk");
        try {
            EngineScriptDownloader.extractAndReplaceTargetSafely(dsStoreOnly, target, root, "demo", true);
            fail("ZIP containing only .DS_Store must be rejected");
        } catch (BusinessException expected) {
            assertTrue(Files.isRegularFile(existing));
            assertEquals("select 1;", Files.readString(existing, StandardCharsets.UTF_8));
        }

        // 2. Only __MACOSX + .gitkeep + 0-byte SQL file + whitespace SQL file
        byte[] junkOnly = createZip(
                "__MACOSX/._init.sql", "junk",
                "db/.gitkeep", "",
                "db/empty.sql", "",
                "db/blank.sql", "   \n\t  "
        );
        try {
            EngineScriptDownloader.extractAndReplaceTargetSafely(junkOnly, target, root, "demo", true);
            fail("ZIP containing only OS junk / placeholders / blank SQL must be rejected");
        } catch (BusinessException expected) {
            assertTrue(Files.isRegularFile(existing));
            assertEquals("select 1;", Files.readString(existing, StandardCharsets.UTF_8));
        }

        // 3. Only status.json (root or nested) must NOT replace existing scripts
        byte[] statusJsonOnly = createZip("status.json", "{\"status\":\"empty\"}");
        try {
            EngineScriptDownloader.extractAndReplaceTargetSafely(statusJsonOnly, target, root, "demo", true);
            fail("ZIP containing only status.json must be rejected");
        } catch (BusinessException expected) {
            assertTrue(Files.isRegularFile(existing));
            assertEquals("select 1;", Files.readString(existing, StandardCharsets.UTF_8));
        }

        byte[] nestedStatusOnly = createZip("meta/status.json", "{\"code\":500,\"msg\":\"no scripts\"}");
        try {
            EngineScriptDownloader.extractAndReplaceTargetSafely(nestedStatusOnly, target, root, "demo", true);
            fail("ZIP containing only meta/status.json must be rejected");
        } catch (BusinessException expected) {
            assertTrue(Files.isRegularFile(existing));
            assertEquals("select 1;", Files.readString(existing, StandardCharsets.UTF_8));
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
