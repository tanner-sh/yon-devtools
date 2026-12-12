package com.tanner;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.tanner.base.BusinessException;
import com.tanner.base.UapHomeProfileDetector;
import com.tanner.bip.script.EngineScriptDownloader;
import com.tanner.bip.yms.ChromeCdpLauncher;
import com.tanner.bip.yms.RdbgaCodec;
import com.tanner.bip.yms.YmsConfigSyncService;
import com.tanner.bip.yms.YmsHomeDeployService;
import com.tanner.bip.ypr.YprArtifactCollector;
import com.tanner.bip.ypr.YprCtlMavenResolver;
import com.tanner.bip.ypr.YprDiscArchiveNormalizer;
import com.tanner.bip.ypr.YprProductYamlModel;
import com.tanner.debug.util.CreatApplicationConfigurationUtil;
import com.tanner.debug.util.UapRunConfigurationExtension;
import com.tanner.extend.action.ExtendCopyUtil;
import com.tanner.script.export.util.ScriptExportTool;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Regression tests for all pure (non-IDE-fixture) items from the ad5422a recheck review
 * (R01, R02, R03, R04, R05, R07, R08, R09, R10, R13, R14, R15).
 */
public class RecheckPureRegressionTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    // R01: Saving an existing product.yaml containing a plaintext secret must refuse to erase it
    @Test
    public void r01_refusesOverwritingExistingProductYamlWithUnbackedPlaintextSecret() throws Exception {
        Path discDir = tempFolder.newFolder("r01-disc").toPath();
        String originalYaml = """
                code: c-r01-demo
                name: R01 测试盘
                showVersion: c.6.0.2605
                productLineCode: c
                ymsConfig:
                  ymsConsoleUrl: https://yms.example.com
                  ymsConsoleEnv: dev
                  ymsConsoleAccessKey: ak-r01
                  ymsConsoleAccessSecret: sole-copy-secret-value
                  authenticationMethod: AKAS
                """;
        Path yamlPath = discDir.resolve("product.yaml");
        Files.writeString(yamlPath, originalYaml, StandardCharsets.UTF_8);

        YprProductYamlModel.YprProductConfig loaded = YprProductYamlModel.loadDiscConfig(discDir);
        assertEquals("sole-copy-secret-value", loaded.getYmsConfig().getYmsConsoleAccessSecret());

        try {
            YprProductYamlModel.saveDiscConfig(discDir, loaded);
            fail("Expected BusinessException refusing to erase sole plaintext secret in product.yaml");
        } catch (BusinessException expected) {
            assertTrue(expected.getMessage().contains("ymsConsoleAccessSecret"));
        }
        assertEquals(
                "Original product.yaml must remain untouched after blocked save",
                originalYaml,
                Files.readString(yamlPath, StandardCharsets.UTF_8)
        );

        // Once caller confirms the secret is safely persisted in PasswordSafe, explicit override succeeds and strips secret
        YprProductYamlModel.saveDiscConfig(discDir, loaded, false, true);
        assertFalse(Files.readString(yamlPath, StandardCharsets.UTF_8).contains("sole-copy-secret-value"));
    }

    // R02: YMS cleanup must NOT delete unrelated user dirs containing generic module.xml or user files mixed into deployed modules
    @Test
    public void r02_ymsCleanPreservesUnrelatedModuleXmlDirectoriesAndMixedUserFiles() throws Exception {
        Path projectRoot = tempFolder.newFolder("r02-proj").toPath();
        Path ymsHome = tempFolder.newFolder("r02-yms-home").toPath();
        Files.writeString(ymsHome.resolve("yms.jar"), "bootstrap", StandardCharsets.UTF_8);

        // 1. Unrelated 1st-level and 2nd-level directories with non-YMS module.xml (<custom/>) + user data.txt
        Path customL1 = Files.createDirectories(ymsHome.resolve("modules/custom"));
        Path customL1Xml = Files.writeString(customL1.resolve("module.xml"), "<custom/>", StandardCharsets.UTF_8);
        Path customL1Data = Files.writeString(customL1.resolve("data.txt"), "keep-l1", StandardCharsets.UTF_8);

        Path customL2 = Files.createDirectories(ymsHome.resolve("modules/group/custom-sub"));
        Path customL2Xml = Files.writeString(customL2.resolve("module.xml"), "<custom/>", StandardCharsets.UTF_8);
        Path customL2Data = Files.writeString(customL2.resolve("data.txt"), "keep-l2", StandardCharsets.UTF_8);

        // 2. Real deployed YMS module dir with a user file mixed alongside WEB-INF/
        Path mixedDeployed = Files.createDirectories(ymsHome.resolve("modules/group/real-mod/WEB-INF/classes/iuap-yms-module"));
        Files.writeString(mixedDeployed.resolve("module.xml"), "<module name=\"real-mod\" context=\"/real\"/>", StandardCharsets.UTF_8);
        Path mixedUserFile = Files.writeString(ymsHome.resolve("modules/group/real-mod/user-notes.txt"), "keep-mixed", StandardCharsets.UTF_8);

        // 3. Pure deployed YMS module dir (should be completely removed along with its empty parent)
        Path pureDeployed = Files.createDirectories(ymsHome.resolve("modules/pure-group/pure-mod/WEB-INF/classes/iuap-yms-module"));
        Files.writeString(pureDeployed.resolve("module.xml"), "<module name=\"pure-mod\" context=\"/pure\"/>", StandardCharsets.UTF_8);

        assertEquals(2, YmsHomeDeployService.scanDeployedModules(ymsHome).size());
        YmsHomeDeployService.cleanYmsHomeDirectory(ymsHome, projectRoot, tempFolder.getRoot().toPath().getParent());

        assertTrue("1st-level unrelated module.xml must survive", Files.isRegularFile(customL1Xml));
        assertTrue("1st-level unrelated data.txt must survive", Files.isRegularFile(customL1Data));
        assertTrue("2nd-level unrelated module.xml must survive", Files.isRegularFile(customL2Xml));
        assertTrue("2nd-level unrelated data.txt must survive", Files.isRegularFile(customL2Data));
        assertFalse("Real deployed WEB-INF must be cleaned", Files.exists(ymsHome.resolve("modules/group/real-mod/WEB-INF")));
        assertTrue("User file mixed inside deployed module dir must survive", Files.isRegularFile(mixedUserFile));
        assertFalse("Pure deployed YMS module dir must be cleaned completely", Files.exists(ymsHome.resolve("modules/pure-group")));
    }

    // R03: A downloaded script ZIP containing only README.txt must NOT replace existing scripts
    @Test
    public void r03_engineScriptDownloadRejectsReadmeTxtOnlyZipAndPreservesPriorScripts() throws Exception {
        Path ws = tempFolder.newFolder("r03-ws").toPath();
        Path targetDir = Files.createDirectories(ws.resolve("demo-scripts"));
        Path priorSql = Files.writeString(
                Files.createDirectories(targetDir.resolve("db")).resolve("prior.sql"),
                "SELECT 'keep-me';",
                StandardCharsets.UTF_8
        );

        byte[] readmeOnlyZip = createZip("README.txt", "No scripts available.");
        try {
            EngineScriptDownloader.extractAndReplaceTargetSafely(readmeOnlyZip, targetDir, ws, "demo", true);
            fail("Expected BusinessException when downloaded ZIP only contains README.txt");
        } catch (BusinessException expected) {
            assertTrue(expected.getMessage().contains("有效脚本"));
        }
        assertTrue("Existing db/prior.sql must survive rejected README.txt download", Files.isRegularFile(priorSql));
        assertEquals("SELECT 'keep-me';", Files.readString(priorSql, StandardCharsets.UTF_8));
    }

    // R04: Adding README.txt to an empty YPR Product archive must NOT pass business payload validation
    @Test
    public void r04_yprArchiveNormalizerRejectsProductArchiveContainingOnlyReadmeTxt() throws Exception {
        Path root = tempFolder.newFolder("r04-ypr").toPath();
        Path disc = Files.createDirectories(root.resolve("disc"));
        Path published = Files.createDirectories(root.resolve("published"));

        Path existingArchive = Files.createDirectories(published.resolve("output/Product")).resolve("existing.tar.gz");
        byte[] existingBytes = "original-published-bytes".getBytes(StandardCharsets.UTF_8);
        Files.write(existingArchive, existingBytes);

        // Product archive with ypr.xml + Application/app/.../README.txt AND resources/README.txt (no WAR/SQL/FE payload)
        Path rawSrc = root.resolve("raw-readme-only");
        Path prodXml = rawSrc.resolve("Product/c-demo/1/1/c-demo_1_1/ypr.xml");
        Files.createDirectories(prodXml.getParent());
        Files.writeString(
                prodXml,
                "<ypr><type>Product</type><code>c-demo</code><name>demo</name><showVersion>c.5.0.2507</showVersion><version>1</version><serialNum>1</serialNum></ypr>",
                StandardCharsets.UTF_8
        );
        Path appDir = rawSrc.resolve("Application/app/1/1/app_1_1");
        Files.createDirectories(appDir.resolve("resources"));
        Files.writeString(
                appDir.resolve("ypr.xml"),
                "<ypr><type>Application</type><code>app</code><archetype>yms</archetype><version>1</version><serialNum>1</serialNum></ypr>",
                StandardCharsets.UTF_8
        );
        Files.writeString(appDir.resolve("README.txt"), "Empty build notice", StandardCharsets.UTF_8);
        Files.writeString(appDir.resolve("resources/README.txt"), "Still not business payload", StandardCharsets.UTF_8);

        Path tar = Files.createDirectories(disc.resolve("output/Product")).resolve("c-demo_c.5.0.2507_1.tar.gz");
        YprDiscArchiveNormalizer.writeDirectoryToTarGz(rawSrc, "c-demo_c.5.0.2507_1", tar);

        try {
            YprArtifactCollector.normalizeAndPublishStagedBuild(
                    List.of(tar), disc, published, List.of("app"), null, false
            );
            fail("Archive containing only README.txt and manifests must be rejected");
        } catch (Exception expected) {
            assertTrue("Expected BusinessException: " + expected, expected instanceof BusinessException);
            assertTrue(expected.getMessage().contains("拒绝发布"));
        }
        assertArrayEquals("Existing published archive must stay untouched", existingBytes, Files.readAllBytes(existingArchive));
        try (var stream = Files.list(published.resolve("output/Product"))) {
            assertEquals("No new archive may be published on validation failure", 1L, stream.count());
        }
    }

    // R05: Shared bill & query template exports must purge dr=1 tombstones before guarded INSERTs
    @Test
    public void r05_sharedTemplateExportPurgesLogicallyDeletedTombstonesBeforeGuardedInserts() throws Exception {
        Map<String, List<Map<String, Object>>> sourceRows = new LinkedHashMap<>();
        sourceRows.put("pub_billtemplet_b", List.of(Map.of("pk_billtemplet_b", "B1", "pk_billtemplet", "T1", "itemkey", "code")));
        sourceRows.put("pub_billtemplet_t", List.of(Map.of("pk_billtemplet_t", "TAB1", "pk_billtemplet", "T1", "tabcode", "head")));
        sourceRows.put("pub_billtemplet", List.of(Map.of("pk_billtemplet", "T1", "nodecode", "NODE_B", "dr", 0)));
        sourceRows.put("pub_query_condition", List.of(Map.of("id", "QC1", "pk_templet", "Q1", "field_code", "vbillcode")));
        sourceRows.put("pub_query_templet", List.of(Map.of("id", "Q1", "node_code", "NODE_B", "dr", 0)));
        sourceRows.put("pub_systemplate", List.of(Map.of("pk_systemplate", "SP1", "funnode", "NODE_A", "templateid", "T1")));

        List<Map<String, String>> config = List.of(
                Map.of("tableName", "pub_billtemplet_b", "sql", "select * from pub_billtemplet_b where pk_billtemplet = ?", "deleteOnlySql", "select * from pub_billtemplet_b where 1=0 and ?=''"),
                Map.of("tableName", "pub_billtemplet_t", "sql", "select * from pub_billtemplet_t where pk_billtemplet = ?", "deleteOnlySql", "select * from pub_billtemplet_t where 1=0 and ?=''"),
                Map.of("tableName", "pub_billtemplet", "sql", "select * from pub_billtemplet where pk_billtemplet = ?", "deleteOnlySql", "select * from pub_billtemplet where 1=0 and ?=''"),
                Map.of("tableName", "pub_query_condition", "sql", "select * from pub_query_condition where pk_templet = ?", "deleteOnlySql", "select * from pub_query_condition where 1=0 and ?=''"),
                Map.of("tableName", "pub_query_templet", "sql", "select * from pub_query_templet where id = ?", "deleteOnlySql", "select * from pub_query_templet where 1=0 and ?=''"),
                Map.of("tableName", "pub_systemplate", "sql", "select * from pub_systemplate where funnode = ?")
        );

        Connection mockConn = createMockQueryConnection(sourceRows);
        List<String> sqls = ScriptExportTool.buildInsertSqlsForConfig(mockConn, config, "NODE_A", false, null, true);

        int idxPurgeBillB = indexOfContaining(sqls, "delete from pub_billtemplet_b where pk_billtemplet = 'T1' and exists (select 1 from pub_billtemplet where pk_billtemplet = 'T1' and dr = 1);");
        int idxPurgeBillT = indexOfContaining(sqls, "delete from pub_billtemplet_t where pk_billtemplet = 'T1' and exists (select 1 from pub_billtemplet where pk_billtemplet = 'T1' and dr = 1);");
        int idxPurgeBill = indexOfContaining(sqls, "delete from pub_billtemplet where pk_billtemplet = 'T1' and dr = 1;");
        int idxPurgeQueryCond = indexOfContaining(sqls, "delete from pub_query_condition where pk_templet = 'Q1' and exists (select 1 from pub_query_templet where id = 'Q1' and dr = 1);");
        int idxPurgeQuery = indexOfContaining(sqls, "delete from pub_query_templet where id = 'Q1' and dr = 1;");
        int idxInsertBillB = indexOfContaining(sqls, "insert into pub_billtemplet_b ");
        int idxInsertBill = indexOfContaining(sqls, "insert into pub_billtemplet ");
        int idxInsertQueryCond = indexOfContaining(sqls, "insert into pub_query_condition ");
        int idxInsertQuery = indexOfContaining(sqls, "insert into pub_query_templet ");

        assertTrue("Must purge dr=1 bill child _b before inserts", idxPurgeBillB >= 0 && idxPurgeBillB < idxInsertBillB);
        assertTrue("Must purge dr=1 bill child _t before inserts", idxPurgeBillT >= 0 && idxPurgeBillT < idxInsertBillB);
        assertTrue("Must purge dr=1 bill master after children and before inserts", idxPurgeBill > idxPurgeBillT && idxPurgeBill < idxInsertBillB);
        assertTrue("Must purge dr=1 query condition before inserts", idxPurgeQueryCond >= 0 && idxPurgeQueryCond < idxInsertQueryCond);
        assertTrue("Must purge dr=1 query master after condition and before inserts", idxPurgeQuery > idxPurgeQueryCond && idxPurgeQuery < idxInsertQueryCond);
        assertTrue("Child insert must precede master insert so WHERE NOT EXISTS holds", idxInsertBillB < idxInsertBill);
        assertTrue("Query condition insert must precede master insert", idxInsertQueryCond < idxInsertQuery);
    }

    // R07: Case-insensitive volumes must detect test.xml vs TEST.xml and dir-segment case collisions before any write
    @Test
    public void r07_extendCopyDetectsCaseInsensitiveCollisionsAcrossComponentsBeforeWriting() throws Exception {
        Path home = tempFolder.newFolder("r07-home").toPath();
        Files.createDirectories(home.resolve("hotwebs/nccloud/WEB-INF"));
        Files.writeString(home.resolve("hotwebs/nccloud/WEB-INF/web.xml"), "<web-app/>", StandardCharsets.UTF_8);

        Path srcRoot = tempFolder.newFolder("r07-src").toPath();
        Path fileA = srcRoot.resolve("compA/src/client/yyconfig/modules/Demo/test.xml");
        Path fileB = srcRoot.resolve("compB/src/client/yyconfig/modules/demo/TEST.xml");
        Files.createDirectories(fileA.getParent());
        Files.createDirectories(fileB.getParent());
        Files.writeString(fileA, "<action name='a'/>", StandardCharsets.UTF_8);
        Files.writeString(fileB, "<action name='b'/>", StandardCharsets.UTF_8);

        boolean caseInsensitive = ExtendCopyUtil.isCaseInsensitiveFileSystem$yon_devtools(home);
        if (caseInsensitive) {
            try {
                ExtendCopyUtil.copyToNCHome(home.toString(), srcRoot, "nccloud", null);
                fail("Expected BusinessException on case-insensitive volume collision between test.xml and TEST.xml");
            } catch (BusinessException expected) {
                assertTrue(expected.getMessage().contains("冲突"));
                assertTrue(expected.getMessage().contains("test.xml"));
                assertTrue(expected.getMessage().contains("TEST.xml"));
            }
            assertFalse(
                    "Nothing must be written to extend/yyconfig before conflict validation completes",
                    Files.exists(home.resolve("hotwebs/nccloud/WEB-INF/extend/yyconfig"))
            );
        } else {
            int copied = ExtendCopyUtil.copyToNCHome(home.toString(), srcRoot, "nccloud", null);
            assertEquals("Case-sensitive volume should copy both distinct files", 2, copied);
        }
    }

    // R08: Explicit target WebApp missing when Home has NO web apps at all must abort instead of creating empty directory
    @Test
    public void r08_extendCopyAbortsWhenExplicitTargetAppMissingAndHomeHasNoWebApps() throws Exception {
        Path emptyHome = tempFolder.newFolder("r08-empty-home").toPath();
        Files.createDirectories(emptyHome.resolve("hotwebs"));

        UapHomeProfileDetector.UapHomeProfile profile = UapHomeProfileDetector.detect(emptyHome);
        assertTrue(profile.getWebApps().isEmpty());

        try {
            profile.resolveExtendDirStrictly("nccloud1");
            fail("Expected BusinessException when explicit app nccloud1 is absent from Home with no webApps");
        } catch (BusinessException expected) {
            assertTrue(expected.getMessage().contains("nccloud1"));
        }

        Path src = tempFolder.newFolder("r08-src").toPath();
        Path xml = src.resolve("yyconfig/modules/demo/action.xml");
        Files.createDirectories(xml.getParent());
        Files.writeString(xml, "<actions/>", StandardCharsets.UTF_8);

        try {
            ExtendCopyUtil.copyToNCHome(emptyHome.toString(), src, "nccloud1", null);
            fail("ExtendCopyUtil must abort instead of creating hotwebs/nccloud1");
        } catch (BusinessException expected) {
            assertTrue(expected.getMessage().contains("nccloud1"));
        }
        assertFalse(
                "Must NOT create nonexistent hotwebs/nccloud1 directory",
                Files.exists(emptyHome.resolve("hotwebs/nccloud1"))
        );
    }

    // R09: Transient Chrome CDP endpoint failure while process is alive must preserve marker as INDETERMINATE and recover later
    @Test
    public void r09_chromeLauncherPreservesMarkerOnTransientEndpointFailureAndRecovers() throws Exception {
        Path profileDir = tempFolder.newFolder("r09-chrome-profile").toPath().toAbsolutePath().normalize();
        String expectedWs = "ws://127.0.0.1:9333/devtools/browser/r09-uuid";
        ChromeCdpLauncher.DebugInstanceMarker marker = new ChromeCdpLauncher.DebugInstanceMarker(
                9333,
                424242L,
                profileDir.toString(),
                "r09-inst-id",
                expectedWs
        );
        ChromeCdpLauncher.INSTANCE.rememberDebugInstance$yon_devtools(profileDir, marker);
        Path markerFile = profileDir.resolve(".cdp-port");
        assertTrue(Files.isRegularFile(markerFile));

        AtomicBoolean endpointResponding = new AtomicBoolean(false);
        kotlin.jvm.functions.Function1<Integer, String> wsFetcher = port -> endpointResponding.get() ? expectedWs : null;
        kotlin.jvm.functions.Function1<Long, Boolean> aliveChecker = pid -> pid == 424242L;
        kotlin.jvm.functions.Function1<Long, String> cmdProvider = pid ->
                "/Applications/Chrome --user-data-dir=" + profileDir + " --yon-devtools-instance=r09-inst-id";

        // Tick 1: endpoint temporarily unresponsive while PID is alive -> INDETERMINATE, port null, marker preserved!
        ChromeCdpLauncher.DebugInstanceProbeResult probe1 = ChromeCdpLauncher.INSTANCE.probeDebugInstance$yon_devtools(
                profileDir, wsFetcher, aliveChecker, cmdProvider
        );
        assertEquals(ChromeCdpLauncher.DebugInstanceProbeStatus.INDETERMINATE, probe1.getStatus());
        assertNull("Unverified indeterminate instance must not be reused", probe1.getPort());
        assertTrue("Disk marker must be preserved during transient endpoint failure", Files.isRegularFile(markerFile));

        // Tick 2: endpoint recovers -> VERIFIED_ALIVE and port 9333 is recovered!
        endpointResponding.set(true);
        Integer recoveredPort = ChromeCdpLauncher.INSTANCE.findAliveDebugPort$yon_devtools(
                profileDir, wsFetcher, aliveChecker, cmdProvider
        );
        assertEquals(Integer.valueOf(9333), recoveredPort);

        // Tick 3: process actually exits -> DEAD and marker cleaned up!
        Integer deadPort = ChromeCdpLauncher.INSTANCE.findAliveDebugPort$yon_devtools(
                profileDir, port -> null, pid -> false, cmdProvider
        );
        assertNull(deadPort);
        assertFalse("Dead instance marker must be deleted once process has exited", Files.exists(markerFile));
    }

    // R10: Clearing debug route across two consecutive ticks must NOT delete user-overridden localhost rdbga via generic revocation
    @Test
    public void r10_chromeCookieSyncPreservesUserOverriddenLocalhostRdbgaWhenRouteClearsAfterTwoTicks() {
        String wbOrigin = "https://wb.example.com";
        List<String> localOrigins = List.of("http://localhost/", "http://127.0.0.1/");

        // Tick 1: plugin actively manages rdbga = "old-managed" and mirrors session cookie
        JsonArray cookiesTick1 = new JsonArray();
        cookiesTick1.add(cookieObj("yht_access_token", "tok-1", "wb.example.com", "/"));
        ChromeCdpLauncher.CookieSyncPlan plan1 = ChromeCdpLauncher.computeCookieSyncPlan(
                cookiesTick1, wbOrigin, "old-managed", localOrigins, Collections.emptySet(), null
        );
        assertTrue(plan1.getActiveMirroredKeys().contains(new kotlin.Pair<>(RdbgaCodec.COOKIE_NAME, "/")));

        // Tick 2: user manually changed localhost's rdbga to "custom-user-route" while workbench still has "old-managed",
        // and plugin route is now cleared ("")
        JsonArray cookiesTick2 = new JsonArray();
        cookiesTick2.add(cookieObj("yht_access_token", "tok-1", "wb.example.com", "/"));
        cookiesTick2.add(cookieObj(RdbgaCodec.COOKIE_NAME, "old-managed", "wb.example.com", "/"));
        cookiesTick2.add(cookieObj(RdbgaCodec.COOKIE_NAME, "custom-user-route", "localhost", "/"));
        cookiesTick2.add(cookieObj(RdbgaCodec.COOKIE_NAME, "old-managed", "127.0.0.1", "/"));

        ChromeCdpLauncher.CookieSyncPlan plan2 = ChromeCdpLauncher.computeCookieSyncPlan(
                cookiesTick2,
                wbOrigin,
                "",
                localOrigins,
                plan1.getActiveMirroredKeys(),
                "old-managed"
        );

        boolean deletesLocalhostRdbga = plan2.getCookiesToDelete().stream()
                .anyMatch(d -> RdbgaCodec.COOKIE_NAME.equals(d.getName()) && d.getUrl().contains("localhost"));
        boolean deletes127Rdbga = plan2.getCookiesToDelete().stream()
                .anyMatch(d -> RdbgaCodec.COOKIE_NAME.equals(d.getName()) && d.getUrl().contains("127.0.0.1"));
        boolean deletesWbRdbga = plan2.getCookiesToDelete().stream()
                .anyMatch(d -> RdbgaCodec.COOKIE_NAME.equals(d.getName()) && d.getUrl().contains("wb.example.com"));

        assertFalse("User-modified localhost rdbga must NEVER be deleted by generic revocation!", deletesLocalhostRdbga);
        assertTrue("Unmodified plugin-owned 127.0.0.1 rdbga should still be cleaned", deletes127Rdbga);
        assertTrue("Unmodified plugin-owned workbench rdbga should still be cleaned", deletesWbRdbga);
    }

    // R13: Trailing blank or bare JVM property overrides (-Duap.hotwebs= / -Duap.hotwebs / -Dnc.server.location=) must be rejected
    @Test
    public void r13_uapLaunchConsistencyRejectsBlankAndBareVmPropertyOverrides() throws Exception {
        Path home = tempFolder.newFolder("r13-home").toPath();
        Path libJar = Files.createDirectories(home.resolve("hotwebs/nccloud/WEB-INF/lib")).resolve("app.jar");
        Files.writeString(libJar, "jar", StandardCharsets.UTF_8);
        Files.writeString(home.resolve("hotwebs/nccloud/WEB-INF/web.xml"), "<web-app/>", StandardCharsets.UTF_8);
        List<Path> libs = List.of(libJar.getParent());

        assertEquals(List.of("nccloud", ""), UapRunConfigurationExtension.extractVmPropertyValues("-Duap.hotwebs=nccloud -Duap.hotwebs=", "uap.hotwebs"));
        assertEquals(List.of("nccloud", ""), UapRunConfigurationExtension.extractVmPropertyValues("-Duap.hotwebs=nccloud -Duap.hotwebs", "uap.hotwebs"));

        String blankHotwebsOverride = UapRunConfigurationExtension.checkLaunchConsistency(
                home.toString(), "nccloud", true, home.toString(),
                "-Dnc.server.location=" + home + " -Duap.hotwebs=nccloud -Duap.hotwebs=",
                CreatApplicationConfigurationUtil.SERVER_CLASS, libs
        );
        assertNotNull("Trailing -Duap.hotwebs= must be rejected", blankHotwebsOverride);

        String bareHotwebsOverride = UapRunConfigurationExtension.checkLaunchConsistency(
                home.toString(), "nccloud", true, home.toString(),
                "-Dnc.server.location=" + home + " -Duap.hotwebs=nccloud -Duap.hotwebs",
                CreatApplicationConfigurationUtil.SERVER_CLASS, libs
        );
        assertNotNull("Trailing bare -Duap.hotwebs must be rejected", bareHotwebsOverride);

        String singleBlankHotwebs = UapRunConfigurationExtension.checkLaunchConsistency(
                home.toString(), "nccloud", true, home.toString(),
                "-Dnc.server.location=" + home + " -Duap.hotwebs=",
                CreatApplicationConfigurationUtil.SERVER_CLASS, libs
        );
        assertNotNull("Single empty -Duap.hotwebs= must be rejected", singleBlankHotwebs);

        String blankLocationOverride = UapRunConfigurationExtension.checkLaunchConsistency(
                home.toString(), "nccloud", true, home.toString(),
                "-Dnc.server.location=" + home + " -Dnc.server.location= -Duap.hotwebs=nccloud",
                CreatApplicationConfigurationUtil.SERVER_CLASS, libs
        );
        assertNotNull("Trailing -Dnc.server.location= must be rejected", blankLocationOverride);

        String bareLocationOverride = UapRunConfigurationExtension.checkLaunchConsistency(
                home.toString(), "nccloud", true, home.toString(),
                "-Dnc.server.location=" + home + " -Dnc.server.location -Duap.hotwebs=nccloud",
                CreatApplicationConfigurationUtil.SERVER_CLASS, libs
        );
        assertNotNull("Trailing bare -Dnc.server.location must be rejected", bareLocationOverride);
    }

    // R14: Non-standard lenient JSON (unquoted keys/values) in ip_node_mapping.json must be rejected
    @Test
    public void r14_ymsRouteValidationRejectsUnquotedNonStandardJson() throws Exception {
        Path configDir = tempFolder.newFolder("r14-config").toPath();
        Path mappingFile = configDir.resolve(YmsConfigSyncService.IP_NODE_MAPPING_FILE);
        Files.writeString(mappingFile, "{demo:{context:unquoted}}", StandardCharsets.UTF_8);

        try {
            YmsConfigSyncService.validateIpNodeMappingFile(mappingFile);
            fail("Non-standard unquoted JSON must be rejected by strict validator");
        } catch (BusinessException expected) {
            assertTrue(expected.getMessage().contains("JSON 格式损坏"));
        }

        Files.writeString(mappingFile, "{\"demo\":{\"context\":\"/demo\"}} trailing", StandardCharsets.UTF_8);
        try {
            YmsConfigSyncService.validateIpNodeMappingFile(mappingFile);
            fail("Trailing tokens after JSON document must be rejected");
        } catch (BusinessException expected) {
            assertTrue(expected.getMessage().contains("JSON 格式损坏"));
        }

        // Valid strict JSON passes
        Files.writeString(mappingFile, "{\"demo\":{\"context\":\"/demo\",\"ip_nodes\":[\"127.0.0.1:62871\"]}}", StandardCharsets.UTF_8);
        YmsConfigSyncService.validateIpNodeMappingFile(mappingFile);
    }

    // R15: Custom YPR kernel JAR must be verified as genuine v2; arbitrary JARs are rejected and not labeled v2
    @Test
    public void r15_yprKernelResolverValidatesCustomJarAndRejectsArbitraryOrV1Jars() throws Exception {
        Path dir = tempFolder.newFolder("r15-jars").toPath();

        // 1. Arbitrary valid JAR containing only a text file
        Path fakeJar = dir.resolve("iuap-ypr-ctl.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(fakeJar))) {
            jos.putNextEntry(new JarEntry("hello.txt"));
            jos.write("not a ypr kernel".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        assertFalse("Fake JAR must not be described as v2", YprCtlMavenResolver.describeResolvedKernel(fakeJar).startsWith("v2"));
        try {
            YprCtlMavenResolver.validateCustomYprCtlJar(fakeJar);
            fail("Expected BusinessException for arbitrary text-only JAR");
        } catch (BusinessException expected) {
            assertTrue(expected.getMessage().contains("校验失败"));
        }

        // 2. Valid v1 JAR with iuap-ypr-ctl pom.properties -> accepted as v1 kernel and version reported
        Path v1Jar = dir.resolve("iuap-ypr-ctl-1.0-SNAPSHOT.jar");
        Manifest v1Mf = new Manifest();
        v1Mf.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        v1Mf.getMainAttributes().put(Attributes.Name.MAIN_CLASS, "org.springframework.boot.loader.JarLauncher");
        v1Mf.getMainAttributes().putValue("Start-Class", "com.yonyou.iuap.ymscloud.ypr.CommandClientApplication");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(v1Jar), v1Mf)) {
            jos.putNextEntry(new JarEntry("META-INF/maven/com.yonyou.iuap/iuap-ypr-ctl/pom.properties"));
            jos.write("version=1.0-SNAPSHOT\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        YprCtlMavenResolver.KernelJarInspection v1Ok = YprCtlMavenResolver.validateCustomYprCtlJar(v1Jar);
        assertTrue(v1Ok.getValidV1Jar());
        assertFalse(v1Ok.getValidV2Jar());
        assertTrue(v1Ok.isLegacyV1());
        assertEquals("1.0-SNAPSHOT", v1Ok.getVersion());
        assertTrue(YprCtlMavenResolver.isLegacyV1YprCtlJar(v1Jar));
        assertTrue(YprCtlMavenResolver.describeResolvedKernel(v1Jar).startsWith("v1:1.0-SNAPSHOT"));

        // 3. Valid v2 JAR with iuap-ypr-ctl-v2 pom.properties -> accepted and version reported
        Path v2Jar = dir.resolve("iuap-ypr-ctl-v2-1.2.3-RELEASE.jar");
        Manifest v2Mf = new Manifest();
        v2Mf.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        v2Mf.getMainAttributes().put(Attributes.Name.MAIN_CLASS, "com.yonyou.iuap.ypr.YprV2Main");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(v2Jar), v2Mf)) {
            jos.putNextEntry(new JarEntry("META-INF/maven/com.yonyou.iuap/iuap-ypr-ctl-v2/pom.properties"));
            jos.write("version=1.2.3-RELEASE\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        YprCtlMavenResolver.KernelJarInspection ok = YprCtlMavenResolver.validateCustomYprCtlJar(v2Jar);
        assertTrue(ok.getValidV2Jar());
        assertEquals("1.2.3-RELEASE", ok.getVersion());
        assertTrue(YprCtlMavenResolver.describeResolvedKernel(v2Jar).startsWith("v2:1.2.3-RELEASE"));
    }

    private static int indexOfContaining(List<String> lines, String fragment) {
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(fragment)) {
                return i;
            }
        }
        return -1;
    }

    private static JsonObject cookieObj(String name, String value, String domain, String path) {
        JsonObject o = new JsonObject();
        o.addProperty("name", name);
        o.addProperty("value", value);
        o.addProperty("domain", domain);
        o.addProperty("path", path);
        return o;
    }

    private static byte[] createZip(String... nameContentPairs) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            for (int i = 0; i < nameContentPairs.length; i += 2) {
                zos.putNextEntry(new ZipEntry(nameContentPairs[i]));
                zos.write(nameContentPairs[i + 1].getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private static Connection createMockQueryConnection(Map<String, List<Map<String, Object>>> tableRows) {
        return (Connection) java.lang.reflect.Proxy.newProxyInstance(
                RecheckPureRegressionTest.class.getClassLoader(),
                new Class[]{Connection.class},
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        String sql = (String) args[0];
                        String matchedTable = tableRows.keySet().stream()
                                .filter(t -> sql.toLowerCase().contains("from " + t.toLowerCase()))
                                .findFirst()
                                .orElse("");
                        List<Map<String, Object>> rows = tableRows.getOrDefault(matchedTable, List.of());
                        return createMockPreparedStatement(rows);
                    }
                    if ("getMetaData".equals(method.getName())) {
                        return null;
                    }
                    if ("close".equals(method.getName())) {
                        return null;
                    }
                    return defaultPrimitive(method.getReturnType());
                }
        );
    }

    private static PreparedStatement createMockPreparedStatement(List<Map<String, Object>> rows) {
        return (PreparedStatement) java.lang.reflect.Proxy.newProxyInstance(
                RecheckPureRegressionTest.class.getClassLoader(),
                new Class[]{PreparedStatement.class},
                (proxy, method, args) -> {
                    if ("executeQuery".equals(method.getName())) {
                        return createMockResultSet(rows);
                    }
                    return defaultPrimitive(method.getReturnType());
                }
        );
    }

    private static ResultSet createMockResultSet(List<Map<String, Object>> rows) {
        List<String> cols = rows.isEmpty() ? List.of() : new ArrayList<>(rows.get(0).keySet());
        int[] cursor = new int[]{-1};
        ResultSetMetaData meta = (ResultSetMetaData) java.lang.reflect.Proxy.newProxyInstance(
                RecheckPureRegressionTest.class.getClassLoader(),
                new Class[]{ResultSetMetaData.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getColumnCount" -> cols.size();
                    case "getColumnLabel" -> cols.get(((Integer) a[0]) - 1);
                    case "getColumnType" -> {
                        Object sample = rows.get(Math.max(0, cursor[0])).get(cols.get(((Integer) a[0]) - 1));
                        yield (sample instanceof Number) ? Types.INTEGER : Types.VARCHAR;
                    }
                    default -> defaultPrimitive(m.getReturnType());
                }
        );
        return (ResultSet) java.lang.reflect.Proxy.newProxyInstance(
                RecheckPureRegressionTest.class.getClassLoader(),
                new Class[]{ResultSet.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getMetaData" -> meta;
                    case "next" -> (++cursor[0]) < rows.size();
                    case "getObject" -> rows.get(cursor[0]).get(cols.get(((Integer) a[0]) - 1));
                    default -> defaultPrimitive(m.getReturnType());
                }
        );
    }

    private static Object defaultPrimitive(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        return null;
    }
}
