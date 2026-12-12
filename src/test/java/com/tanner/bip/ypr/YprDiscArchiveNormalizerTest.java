package com.tanner.bip.ypr;

import com.tanner.bip.client.BipEndpointResolver;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class YprDiscArchiveNormalizerTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void stagesV1SqlModuleAsZipWithoutPlainModuleXmlAndDirectDbRoot() throws Exception {
        Path ws = tempFolder.newFolder("ws-sql-v1").toPath();
        Path sqlModDir = Files.createDirectories(ws.resolve("i-fi-fi-qsjk-scripts"));
        Files.writeString(
                sqlModDir.resolve("module.xml"),
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><module name=\"i-fi-fi-qsjk-scripts\" description=\"清算脚本\"><service_type>sql</service_type></module>",
                StandardCharsets.UTF_8
        );
        Files.createDirectories(sqlModDir.resolve("scripts/db/patch/rdb/V5_R0_2507"));
        Files.writeString(sqlModDir.resolve("scripts/db/DBDescribe.xml"), "<service/>", StandardCharsets.UTF_8);
        Files.writeString(sqlModDir.resolve("scripts/db/patch/rdb/V5_R0_2507/001.sql"), "SELECT 1;", StandardCharsets.UTF_8);

        List<BipSqlModuleScanner.SqlScriptModule> mods = BipSqlModuleScanner.scanWorkspace(ws);
        assertEquals(1, mods.size());

        Path discDir = Files.createDirectories(ws.resolve("disks/qsjk_bipv5"));
        YprArtifactCollector.stageSqlScriptModules(mods, discDir, true);

        Path pkgModDir = discDir.resolve("package/i-fi-fi-qsjk-scripts");
        assertFalse("v1 SQL staging must not leave bare module.xml that triggers ZipException",
                Files.exists(pkgModDir.resolve("module.xml")));
        Path sqlZip = pkgModDir.resolve("i-fi-fi-qsjk-scripts.zip");
        assertTrue(Files.isRegularFile(sqlZip));
        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(sqlZip), StandardCharsets.UTF_8)) {
            ZipEntry entry = zis.getNextEntry();
            assertNotNull(entry);
            assertEquals("module.xml", entry.getName());
            String xml = new String(zis.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(xml.contains("<service_type>sql</service_type>"));
        }
        assertTrue("v1 DBDescribe.xml must be directly at package/<mod>/db/DBDescribe.xml",
                Files.isRegularFile(pkgModDir.resolve("db/DBDescribe.xml")));
        assertTrue(Files.isRegularFile(pkgModDir.resolve("db/patch/rdb/V5_R0_2507/001.sql")));
    }

    @Test
    public void buildsYprGenerateYmsJsonRequestAndExtractsTreeVoDataArray() {
        List<String> urls = BipEndpointResolver.buildYprGenerateYmsJsonCandidateUrls("http://10.16.53.50");
        assertEquals(
                List.of(
                        "http://10.16.53.50/iuap-yms-manage/confcenter/api/v2/config/generate/ymsjson",
                        "http://10.16.53.50/confcenter/api/v2/config/generate/ymsjson"
                ),
                urls
        );
        assertEquals(
                "http://10.16.53.50/iuap-yms-manage/confcenter/web/v2/config/generate/ymsjson",
                BipEndpointResolver.translateEndpointUrl(urls.get(0), BipEndpointResolver.AuthMode.COOKIE)
        );

        String reqBody = YprArtifactCollector.buildGenerateYmsJsonRequestBody(List.of("i-fi-fi-qsjk"), "dev", true);
        assertTrue(reqBody.contains("\"exclusiveMiddleware\":null"));
        assertTrue(reqBody.contains("\"groupCodes\":[\"i-fi-fi-qsjk\"]"));
        assertTrue(reqBody.contains("\"env\":\"dev\""));
        assertTrue(reqBody.contains("\"onlyModule\":true"));

        String serverResp = "{\"code\":200,\"message\":\"success\",\"data\":[{\"treeVo\":{\"domainCode\":\"YONBIP\"}}]}";
        assertEquals("[{\"treeVo\":{\"domainCode\":\"YONBIP\"}}]", YprArtifactCollector.extractYmsTreeDataArrayJson(serverResp));
    }

    @Test
    public void normalizesV5AndV6AndR6DiscArchivesPermissionsMetadataYmsJsonAndMultilang() throws Exception {
        // 1. Test V5 (`c.5.0.2507`) normalization from simulated v1 output
        Path discV5 = createDiscWithConfig("i-fi-fi-qsjk", "金融清算", "c.5.0.2507", false);
        Path rawV5Tar = createSimulatedV1ProductBuild(discV5, "i-fi-fi-qsjk", "c.5.0.2507", "0405002507", "20261211140000");

        Path normV5Tar = YprDiscArchiveNormalizer.normalizeArchive(rawV5Tar, discV5);
        assertEquals("i-fi-fi-qsjk_c.5.0.2507_20261211140000.tar.gz", normV5Tar.getFileName().toString());

        Path extractedV5 = tempFolder.newFolder("extracted-v5").toPath();
        YprDiscArchiveNormalizer.extractTarGzToDirectory(normV5Tar, extractedV5);
        Path v5Root = extractedV5.resolve("i-fi-fi-qsjk_c.5.0.2507_20261211140000");
        assertTrue(Files.isDirectory(v5Root));

        // Verify POSIX 0755 permissions, zero _disabled_, Product innerCode relocated to 10405002507, .index json, README.md
        Set<PosixFilePermission> rootPerms = Files.getPosixFilePermissions(v5Root);
        assertTrue(rootPerms.contains(PosixFilePermission.OWNER_READ));
        assertTrue(rootPerms.contains(PosixFilePermission.OWNER_EXECUTE));
        assertTrue(rootPerms.contains(PosixFilePermission.OTHERS_READ));
        assertTrue(rootPerms.contains(PosixFilePermission.OTHERS_EXECUTE));

        assertFalse("Stray _disabled_ tracking files must be removed",
                Files.exists(v5Root.resolve("MavenRepo/commons-codec/commons-codec/1.15/_disabled_")));
        assertTrue(Files.isRegularFile(v5Root.resolve("MavenRepo/commons-codec/commons-codec/1.15/commons-codec-1.15.jar")));

        Path v5ProdInner = v5Root.resolve("Product/i-fi-fi-qsjk/10405002507/20261211140000/i-fi-fi-qsjk_10405002507_20261211140000");
        assertTrue(Files.isDirectory(v5ProdInner.resolve("resources/redis")));
        assertTrue(Files.isDirectory(v5ProdInner.resolve("resources/MavenRepo")));
        assertFalse(Files.exists(v5ProdInner.resolve("resources/deploy")));
        assertFalse(Files.exists(v5ProdInner.resolve("resources/yms.json")));
        assertTrue(Files.isRegularFile(v5ProdInner.resolve("README.md")));
        assertFalse("V5 needMultilang=false must not generate ypr_en_US.xml", Files.exists(v5ProdInner.resolve("ypr_en_US.xml")));
        assertTrue(Files.isRegularFile(v5Root.resolve("Product/.index/i-fi-fi-qsjk_c.5.0.2507_20261211140000.json")));
        assertFalse("v1 Application/.index must be removed", Files.exists(v5Root.resolve("Application/.index")));

        String prodXml = Files.readString(v5ProdInner.resolve("ypr.xml"), StandardCharsets.UTF_8);
        assertTrue(prodXml.contains("<version>10405002507</version>"));
        assertTrue(prodXml.contains("<ymsEnv>dev</ymsEnv>"));
        assertTrue(prodXml.contains("<domainCloud>fi</domainCloud>"));
        assertTrue(prodXml.contains("<archetype>sql</archetype>"));

        // Verify SQL module dummy files removed, nested db flattened, and conf/yms.json injected
        Path sqlAppInner = v5Root.resolve(
                "Application/i-fi-fi-qsjk-scripts/e35b7bf8/20261211-0-20261211140000-local/i-fi-fi-qsjk-scripts_e35b7bf8_20261211-0-20261211140000-local"
        );
        assertFalse(Files.exists(sqlAppInner.resolve("resources/i-fi-fi-qsjk-scripts")));
        assertFalse(Files.exists(sqlAppInner.resolve("resources/module")));
        assertTrue(Files.isRegularFile(sqlAppInner.resolve("resources/db/DBDescribe.xml")));
        assertTrue(Files.isRegularFile(sqlAppInner.resolve("resources/conf/yms.json")));
        String sqlYprXml = Files.readString(sqlAppInner.resolve("ypr.xml"), StandardCharsets.UTF_8);
        assertTrue(sqlYprXml.contains("<parentType>Product</parentType>"));
        assertTrue(sqlYprXml.contains("<parentVersion>10405002507</parentVersion>"));

        // 2. Test V6 (`c.6.0.2605`) dot-delimited package rename + 10406002605 innerCode + multilingual ypr_*.xml + long PAX paths
        Path discV6 = createDiscWithConfig("i-fi-fi-qsjk", "金融清算V6", "c.6.0.2605", true);
        Path rawV6Tar = createSimulatedV1ProductBuild(discV6, "i-fi-fi-qsjk", "c.6.0.2605", "10406002605", "20261211150000");

        Path normV6Tar = YprDiscArchiveNormalizer.normalizeArchive(rawV6Tar, discV6);
        assertEquals("V6 package must use dot delimiter before serialNum",
                "i-fi-fi-qsjk_c.6.0.2605.20261211150000.tar.gz", normV6Tar.getFileName().toString());
        assertFalse("Old underscore V6 tar.gz must be replaced", Files.exists(rawV6Tar));

        Path extractedV6 = tempFolder.newFolder("extracted-v6").toPath();
        YprDiscArchiveNormalizer.extractTarGzToDirectory(normV6Tar, extractedV6);
        Path v6Root = extractedV6.resolve("i-fi-fi-qsjk_c.6.0.2605.20261211150000");
        Path v6ProdInner = v6Root.resolve("Product/i-fi-fi-qsjk/10406002605/20261211150000/i-fi-fi-qsjk_10406002605_20261211150000");
        assertTrue(Files.isRegularFile(v6ProdInner.resolve("ypr_zh_CN.xml")));
        assertTrue(Files.isRegularFile(v6ProdInner.resolve("ypr_en_US.xml")));
        assertTrue(Files.isRegularFile(v6ProdInner.resolve("ypr_zh_TW.xml")));
        assertTrue(Files.isRegularFile(v6Root.resolve("Product/.index/i-fi-fi-qsjk_c.6.0.2605.20261211150000.json")));

        // 3. Test R6 (`c.V3.R6_2407`) underscore package name + 0403062407 innerCode
        assertEquals(
                "i-fi-fi-qsjk_c.V3.R6_2407_20261211160000",
                YprDiscArchiveNormalizer.computeCanonicalProductPackageName("i-fi-fi-qsjk", "c.V3.R6_2407", "20261211160000")
        );

        // 4. Archive normalizer path boundary validation rejects traversal in productCode / serialNum / Application ypr.xml <code>
        org.junit.Assert.assertThrows(
                com.tanner.base.BusinessException.class,
                () -> YprDiscArchiveNormalizer.computeCanonicalProductPackageName("../escape", "c.5.0.2507", "20261211")
        );
        org.junit.Assert.assertThrows(
                com.tanner.base.BusinessException.class,
                () -> YprDiscArchiveNormalizer.requireSafeArchiveSegment("../../outside", "Application 编码")
        );

        Path discEvil = createDiscWithConfig("c-evil", "测试", "c.5.0.2508", false);
        Path outsideVictim = Files.createDirectories(discEvil.resolve("victim-keep"));
        Path victimFile = Files.writeString(outsideVictim.resolve("keep.txt"), "alive", StandardCharsets.UTF_8);
        Path rawEvilTar = createSimulatedV1ProductBuild(discEvil, "c-evil", "c.5.0.2508", "10405002508", "20261211170000");
        Path evilAppXml = discEvil.resolve(
                "output/Product/c-evil_c.5.0.2508_20261211170000/Application/i-fi-fi-qsjk-scripts/e35b7bf8/20261211-0-20261211140000-local/i-fi-fi-qsjk-scripts_e35b7bf8_20261211-0-20261211140000-local/ypr.xml"
        );
        Files.writeString(
                evilAppXml,
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><ypr><type>Application</type><code>../../../../../../victim-keep</code><archetype>sql</archetype></ypr>",
                StandardCharsets.UTF_8
        );
        org.junit.Assert.assertThrows(
                com.tanner.base.BusinessException.class,
                () -> YprDiscArchiveNormalizer.normalizeArchive(rawEvilTar, discEvil)
        );
        assertTrue("Outside directory must survive tampered Application ypr.xml <code>", Files.isRegularFile(victimFile));

        // 5. Normalizing an exploded sibling build directory containing hard-linked files MUST NOT mutate original inode permissions or content!
        Path discHardlink = createDiscWithConfig("c-hl", "硬链接隔离", "c.5.0.2509", false);
        Path rawHlTar = createSimulatedV1ProductBuild(discHardlink, "c-hl", "c.5.0.2509", "10405002509", "20261211180000");
        Path sourceReadonlyJar = discHardlink.resolve("original-readonly.jar");
        Files.writeString(sourceReadonlyJar, "immutable-jar", StandardCharsets.UTF_8);
        Set<PosixFilePermission> mode0600 = Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
        Files.setPosixFilePermissions(sourceReadonlyJar, mode0600);

        Path explodedJarSlot = discHardlink.resolve(
                "output/Product/c-hl_c.5.0.2509_20261211180000/MavenRepo/commons-codec/commons-codec/1.15/commons-codec-1.15.jar"
        );
        Files.deleteIfExists(explodedJarSlot);
        Files.createLink(explodedJarSlot, sourceReadonlyJar);

        YprDiscArchiveNormalizer.normalizeArchive(rawHlTar, discHardlink);
        assertEquals(
                "Original hard-linked file permissions must remain 0600 (never mutated to 0755 by normalizer!)",
                mode0600,
                Files.getPosixFilePermissions(sourceReadonlyJar)
        );
    }

    @Test
    public void rejectsCorruptOrEmptyDiscArchivesEvenWhenEmptySiblingDirectoryExists() throws Exception {
        Path discDir = createDiscWithConfig("c-bad", "空盘测试", "c.5.0.2507", false);
        Path outDir = Files.createDirectories(discDir.resolve("output/Product"));

        // 1. 7-byte corrupt tar.gz paired with empty sibling dir bad/ -> must throw BusinessException
        Path badTar = outDir.resolve("bad.tar.gz");
        Files.writeString(badTar, "not-tgz", StandardCharsets.UTF_8);
        Files.createDirectories(outDir.resolve("bad"));
        org.junit.Assert.assertThrows(
                com.tanner.base.BusinessException.class,
                () -> YprDiscArchiveNormalizer.normalizeArchive(badTar, discDir)
        );

        // 2. Valid tar.gz archive containing only empty directories (no Product/Patch ypr.xml) -> must throw
        Path emptySrc = Files.createDirectories(tempFolder.newFolder("empty-src").toPath());
        Files.createDirectories(emptySrc.resolve("Product"));
        Path emptyTar = outDir.resolve("empty-only.tar.gz");
        YprDiscArchiveNormalizer.writeDirectoryToTarGz(emptySrc, "empty-only", emptyTar);
        org.junit.Assert.assertThrows(
                com.tanner.base.BusinessException.class,
                () -> YprDiscArchiveNormalizer.normalizeArchive(emptyTar, discDir)
        );

        // 3. R2: Valid tar.gz containing ONLY Product/ypr.xml (no Application/MavenRepo payload) MUST be rejected
        //    even though normalization would otherwise generate README.md / Product/.index / ypr_*.xml!
        Path manifestOnlySrc = Files.createDirectories(tempFolder.newFolder("manifest-only-src").toPath());
        Path prodInner = Files.createDirectories(
                manifestOnlySrc.resolve("Product/c-bad/10405002507/20261212100000/c-bad_10405002507_20261212100000")
        );
        Files.writeString(
                prodInner.resolve("ypr.xml"),
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <ypr>
                  <type>Product</type>
                  <code>c-bad</code>
                  <name>空盘测试</name>
                  <showVersion>c.5.0.2507</showVersion>
                  <version>10405002507</version>
                  <serialNum>20261212100000</serialNum>
                  <dependencies>
                    <dependency><type>Application</type><code>app</code></dependency>
                  </dependencies>
                </ypr>
                """,
                StandardCharsets.UTF_8
        );
        Path manifestOnlyTar = outDir.resolve("c-bad_c.5.0.2507_20261212100000.tar.gz");
        YprDiscArchiveNormalizer.writeDirectoryToTarGz(manifestOnlySrc, "c-bad_c.5.0.2507_20261212100000", manifestOnlyTar);
        org.junit.Assert.assertThrows(
                com.tanner.base.BusinessException.class,
                () -> YprDiscArchiveNormalizer.normalizeArchive(manifestOnlyTar, discDir, null, List.of("app"))
        );
        org.junit.Assert.assertThrows(
                com.tanner.base.BusinessException.class,
                () -> YprDiscArchiveNormalizer.normalizeArchive(manifestOnlyTar, discDir)
        );
    }

    private Path createDiscWithConfig(String code, String name, String showVersion, boolean needMultilang) throws Exception {
        Path discDir = tempFolder.newFolder("disc-" + showVersion.replace('.', '_')).toPath();
        YprProductYamlModel.YprProductConfig cfg = new YprProductYamlModel.YprProductConfig();
        cfg.setCode(code);
        cfg.setName(name);
        cfg.setDescription(code);
        cfg.setShowVersion(showVersion);
        cfg.setProductLineCode("c");
        cfg.setProductLine("行业产品");
        cfg.setDomainCloud("fi");
        cfg.setDomainCloudName("财务云");
        cfg.setDomain("fi");
        cfg.setDomainName("金融");
        cfg.setNeedMultilang(needMultilang);
        cfg.getYmsConfig().setYmsConsoleUrl("http://10.16.53.50");
        cfg.getYmsConfig().setYmsConsoleEnv("dev");
        YprProductYamlModel.saveDiscConfig(discDir, cfg);

        Path ymsApps = Files.createDirectories(discDir.resolve(YprArtifactCollector.LOCAL_YMS_APPS_DIR_REL));
        Files.writeString(
                ymsApps.resolve("i-fi-fi-qsjk-scripts.json"),
                "[{\"treeVo\":{\"domainCode\":\"YONBIP\"}}]",
                StandardCharsets.UTF_8
        );
        return discDir;
    }

    private Path createSimulatedV1ProductBuild(
            Path discDir,
            String code,
            String showVersion,
            String rawInnerVer,
            String serialNum
    ) throws Exception {
        String rawPkgName = code + "_" + showVersion + "_" + serialNum;
        Path buildDir = Files.createDirectories(discDir.resolve("output/Product").resolve(rawPkgName));

        // Simulated MavenRepo with stray _disabled_
        Path mavenCoord = Files.createDirectories(buildDir.resolve("MavenRepo/commons-codec/commons-codec/1.15"));
        Files.writeString(mavenCoord.resolve("_disabled_"), "central=", StandardCharsets.UTF_8);
        Files.writeString(mavenCoord.resolve("commons-codec-1.15.jar"), "jar-bytes", StandardCharsets.UTF_8);

        // Simulated v1 Product dir
        Path prodInner = Files.createDirectories(
                buildDir.resolve("Product").resolve(code).resolve(rawInnerVer).resolve(serialNum)
                        .resolve(code + "_" + rawInnerVer + "_" + serialNum)
        );
        Files.createDirectories(prodInner.resolve("resources/deploy"));
        Files.writeString(prodInner.resolve("resources/deploy/standard.xml"), "<deployments/>", StandardCharsets.UTF_8);
        Files.writeString(prodInner.resolve("resources/yms.json"), "{\"wrong\":\"root\"}", StandardCharsets.UTF_8);
        Files.writeString(
                prodInner.resolve("ypr.xml"),
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                        "<ypr>\n" +
                        "  <type>Product</type>\n" +
                        "  <name>金融清算</name>\n" +
                        "  <code>" + code + "</code>\n" +
                        "  <archetype>solo</archetype>\n" +
                        "  <version>" + rawInnerVer + "</version>\n" +
                        "  <showVersion>" + showVersion + "</showVersion>\n" +
                        "  <serialNum>" + serialNum + "</serialNum>\n" +
                        "  <ts>2026-12-11 14:00:00</ts>\n" +
                        "  <dependencies>\n" +
                        "    <dependency>\n" +
                        "      <type>Application</type>\n" +
                        "      <name>i-fi-fi-qsjk-scripts</name>\n" +
                        "      <code>i-fi-fi-qsjk-scripts</code>\n" +
                        "      <version>e35b7bf8</version>\n" +
                        "      <serialNum>20261211-0-20261211140000-local</serialNum>\n" +
                        "    </dependency>\n" +
                        "  </dependencies>\n" +
                        "</ypr>",
                StandardCharsets.UTF_8
        );

        // Simulated v1 Application/.index and SQL application with bogus artifact + nested db + long path (>200 chars)
        Files.createDirectories(buildDir.resolve("Application/.index"));
        Files.writeString(buildDir.resolve("Application/.index/dummy.json"), "{}", StandardCharsets.UTF_8);

        Path sqlInner = Files.createDirectories(
                buildDir.resolve("Application/i-fi-fi-qsjk-scripts/e35b7bf8/20261211-0-20261211140000-local/i-fi-fi-qsjk-scripts_e35b7bf8_20261211-0-20261211140000-local")
        );
        Files.createDirectories(sqlInner.resolve("resources/i-fi-fi-qsjk-scripts"));
        Files.writeString(sqlInner.resolve("resources/i-fi-fi-qsjk-scripts/i-fi-fi-qsjk-scripts."), "<module/>", StandardCharsets.UTF_8);
        Files.createDirectories(sqlInner.resolve("resources/module"));
        Files.writeString(
                sqlInner.resolve("resources/module/module.xml"),
                "<module name=\"i-fi-fi-qsjk-scripts\"><service_type>sql</service_type></module>",
                StandardCharsets.UTF_8
        );
        Path nestedDb = Files.createDirectories(
                sqlInner.resolve("resources/db/i-fi-fi-qsjk-scripts/db/patch/rdb/V5_R0_2507/TenantSelfYONBIPififiqsjk/0010_iuap_common/DML/0040_iuap_workbench_register")
        );
        Files.writeString(sqlInner.resolve("resources/db/i-fi-fi-qsjk-scripts/db/DBDescribe.xml"), "<service/>", StandardCharsets.UTF_8);
        Files.writeString(
                nestedDb.resolve("4001-license_material_package_relation-1796967208668_with_uc_long_chinese_测试.sql"),
                "INSERT INTO t VALUES(1);",
                StandardCharsets.UTF_8
        );
        Files.writeString(
                sqlInner.resolve("ypr.xml"),
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                        "<ypr>\n" +
                        "  <type>Application</type>\n" +
                        "  <name>i-fi-fi-qsjk-scripts</name>\n" +
                        "  <code>i-fi-fi-qsjk-scripts</code>\n" +
                        "  <archetype>sql</archetype>\n" +
                        "  <version>e35b7bf8</version>\n" +
                        "  <serialNum>20261211-0-20261211140000-local</serialNum>\n" +
                        "  <updateTime>2026-12-11 14:00:00</updateTime>\n" +
                        "</ypr>",
                StandardCharsets.UTF_8
        );

        Path rawTarGz = discDir.resolve("output/Product").resolve(rawPkgName + ".tar.gz");
        Files.writeString(rawTarGz, "placeholder-before-normalize", StandardCharsets.UTF_8);
        return rawTarGz;
    }
}
