package com.tanner.bip.ypr;

import com.tanner.base.BusinessException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class YprArtifactCollectorAndCtlTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void stagesBackendWarFrontendZipDbScriptsAndPurgesDsStore() throws Exception {
        Path discDir = tempFolder.newFolder("disc-demo").toPath();

        // 1. Stage backend *-module.war
        Path fakeTarget = tempFolder.newFolder("be-target").toPath();
        Path warFile = fakeTarget.resolve("yonbip-fi-demo-module.war");
        Files.writeString(warFile, "fake-war-binary", StandardCharsets.UTF_8);

        Path stagedWar = YprArtifactCollector.stageBackendWarFile(discDir, warFile);
        assertEquals(
                discDir.resolve("package/yonbip-fi-demo/yonbip-fi-demo-module.war"),
                stagedWar
        );
        assertTrue(Files.isRegularFile(stagedWar));

        // 2. Package frontend dist + package.json + synthetic module.xml while skipping .DS_Store
        Path feDir = tempFolder.newFolder("fe-app").toPath();
        Files.writeString(feDir.resolve("package.json"), "{\"name\":\"yonbip-fi-fe\"}", StandardCharsets.UTF_8);
        Path distDir = Files.createDirectories(feDir.resolve("dist/assets"));
        Files.writeString(feDir.resolve("dist/index.html"), "<html></html>", StandardCharsets.UTF_8);
        Files.writeString(distDir.resolve("app.js"), "console.log(1);", StandardCharsets.UTF_8);
        Files.writeString(distDir.resolve(".DS_Store"), "mac-junk", StandardCharsets.UTF_8);

        Path feZip = YprArtifactCollector.packageFrontendBuildOutput(feDir, "ynf-yonbip-fi", discDir);
        assertEquals(discDir.resolve("package/ynf-yonbip-fi/ynf-yonbip-fi.zip"), feZip);

        Set<String> zipEntries = new HashSet<>();
        String extractedModuleXml = "";
        String extractedPrivateVer = "";
        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(feZip), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                zipEntries.add(entry.getName());
                if (entry.getName().equals("ynf-yonbip-fi/module.xml")) {
                    extractedModuleXml = new String(zis.readAllBytes(), StandardCharsets.UTF_8);
                } else if (entry.getName().equals("ynf-yonbip-fi/version/private_version.json")) {
                    extractedPrivateVer = new String(zis.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        assertTrue("Must contain explicit root directory entry for v1 queryModuleXmlPath", zipEntries.contains("ynf-yonbip-fi/"));
        assertTrue(zipEntries.contains("ynf-yonbip-fi/module.xml"));
        assertTrue(zipEntries.contains("ynf-yonbip-fi/version/"));
        assertTrue(zipEntries.contains("ynf-yonbip-fi/version/private_version.json"));
        assertTrue(extractedModuleXml.contains("<nginx_mode>ucf</nginx_mode>"));
        assertTrue(extractedPrivateVer.contains("\"project\":\"ynf-yonbip-fi\""));
        assertTrue(zipEntries.stream().anyMatch(name -> name.matches("ynf-yonbip-fi/\\d{8}-\\d{6}/index\\.html")));
        assertTrue(zipEntries.stream().anyMatch(name -> name.matches("ynf-yonbip-fi/\\d{8}-\\d{6}/assets/app\\.js")));
        assertTrue(zipEntries.stream().anyMatch(name -> name.matches("ynf-yonbip-fi/\\d{8}-\\d{6}/package\\.json")));
        assertTrue(zipEntries.stream().anyMatch(name -> name.matches("ynf-yonbip-fi/\\d{8}-\\d{6}/version\\.json")));
        assertFalse(zipEntries.stream().anyMatch(name -> name.endsWith(".DS_Store")));

        // 3. Sync DB scripts and purge stray .DS_Store files under package/
        Path srcDb = Files.createDirectories(tempFolder.newFolder("src-scripts").toPath().resolve("mysql"));
        Files.writeString(srcDb.resolve("01_ddl.sql"), "CREATE TABLE t1(id INT);", StandardCharsets.UTF_8);
        int copiedScripts = YprArtifactCollector.syncDatabaseScripts(srcDb.getParent(), discDir.resolve("scripts"));
        assertEquals(1, copiedScripts);
        assertTrue(Files.isRegularFile(discDir.resolve("scripts/mysql/01_ddl.sql")));

        Path strayDsStore = discDir.resolve("package/yonbip-fi-demo/.DS_Store");
        Files.writeString(strayDsStore, "junk", StandardCharsets.UTF_8);
        int purged = YprArtifactCollector.purgeDsStoreFiles(discDir.resolve("package"));
        assertEquals(1, purged);
        assertFalse(Files.exists(strayDsStore));
    }

    @Test
    public void buildsYprCtlMavenPathAndAllThreeCliCommandModes() throws Exception {
        Path m2 = Paths.get("/Users/demo/.m2/repository");
        Path jarPath = YprCtlMavenResolver.computeLocalRepoJarPath(m2, "1.0.0-RELEASE");
        assertEquals(
                Paths.get("/Users/demo/.m2/repository/com/yonyou/iuap/iuap-ypr-ctl-v2/1.0.0-RELEASE/iuap-ypr-ctl-v2-1.0.0-RELEASE.jar"),
                jarPath
        );

        Path discDir = Paths.get("/tmp/ws/disks/demo");
        Path settingsXml = Paths.get("/tmp/ws/.yon-devtools/maven/settings.xml");

        List<String> productArgs = YprCtlMavenResolver.buildCliArguments(new YprCtlMavenResolver.YprCtlRequest(
                YprCtlMavenResolver.YprBuildMode.PRODUCT_DISC,
                discDir,
                settingsXml,
                List.of(),
                "",
                "",
                null,
                "",
                "",
                "EMERGENCY",
                "c.5.0.2507"
        ));
        assertEquals(List.of("product", "--setting-path", settingsXml.toString()), productArgs);

        List<String> patchArgs = YprCtlMavenResolver.buildCliArguments(new YprCtlMavenResolver.YprCtlRequest(
                YprCtlMavenResolver.YprBuildMode.QP_PATCH,
                discDir,
                settingsXml,
                List.of("mod-be", "mod-fe"),
                "c-demo_c.6.0.2605.26080999.tar.gz",
                "",
                null,
                "",
                "",
                "EMERGENCY",
                "c.6.0.2605"
        ));
        assertEquals(
                List.of(
                        "patch",
                        "--modules", "mod-be,mod-fe",
                        "--baseline-product-serialNum", "26080999",
                        "--patchUsage", "EMERGENCY",
                        "--setting-path", settingsXml.toString()
                ),
                patchArgs
        );

        Path yprRepo = Paths.get("/tmp/local-ypr-repo");
        List<String> appPatchArgs = YprCtlMavenResolver.buildCliArguments(new YprCtlMavenResolver.YprCtlRequest(
                YprCtlMavenResolver.YprBuildMode.APP_PATCH,
                discDir,
                settingsXml,
                List.of("mod-be"),
                "SN-001",
                "c.5.0.2507",
                yprRepo,
                "prod-code",
                "prod-name",
                "EMERGENCY",
                "c.5.0.2507"
        ));
        assertTrue(appPatchArgs.contains("app-patch"));
        assertTrue(appPatchArgs.contains("--ypr-path"));
        assertTrue(appPatchArgs.contains(yprRepo.toString()));
        assertTrue(appPatchArgs.contains("--product-code"));
    }

    @Test
    public void packagesMdfBuildProductPreservingDomainKeySubtreeAndRootModuleXml() throws Exception {
        Path discDir = tempFolder.newFolder("disc-mdf").toPath();
        Path mdfFeDir = tempFolder.newFolder("i-fi-demo-fe").toPath();
        Files.writeString(
                mdfFeDir.resolve("package.json"),
                "{\"name\":\"i-fi-demo\",\"domainKey\":\"i-fi-demo\"}",
                StandardCharsets.UTF_8
        );
        Files.writeString(
                mdfFeDir.resolve("module.xml"),
                "<module name=\"i-fi-demo-fe\"><nginx_mode>mdf</nginx_mode></module>",
                StandardCharsets.UTF_8
        );
        Path bpDomain = Files.createDirectories(mdfFeDir.resolve("yonyoucloud-buildproduct/i-fi-demo/20261210"));
        Path bpVer = Files.createDirectories(mdfFeDir.resolve("yonyoucloud-buildproduct/i-fi-demo/version"));
        Files.copy(mdfFeDir.resolve("module.xml"), mdfFeDir.resolve("yonyoucloud-buildproduct/i-fi-demo/module.xml"));
        Files.writeString(bpVer.resolve("private_version.json"), "{\"version\":\"20261210\"}", StandardCharsets.UTF_8);
        Files.writeString(bpDomain.resolve("index.js"), "console.log('mdf');", StandardCharsets.UTF_8);

        Path feZip = YprArtifactCollector.packageFrontendBuildOutput(mdfFeDir, "i-fi-demo-fe", discDir, "i-fi-demo");
        assertEquals(discDir.resolve("package/i-fi-demo-fe/i-fi-demo-fe.zip"), feZip);

        Set<String> entries = new HashSet<>();
        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(feZip), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entries.add(entry.getName());
            }
        }
        assertTrue("Must include explicit directory entry for v1 queryModuleXmlPath", entries.contains("i-fi-demo/"));
        assertTrue(entries.contains("i-fi-demo/module.xml"));
        assertTrue(entries.contains("i-fi-demo/version/private_version.json"));
        assertTrue(entries.contains("i-fi-demo/20261210/index.js"));
        assertFalse("Must not pollute yonyoucloud-buildproduct zip root with extra module.xml", entries.contains("module.xml"));
        assertFalse(entries.contains("package.json"));
    }

    @Test
    public void createsMavenShimInProjectWorkDirAndSyncsExternalScriptSourcePreservingYprLayout() throws Exception {
        Path ws = tempFolder.newFolder("ypr-ws").toPath();
        Path discDir = Files.createDirectories(ws.resolve("disks/c-demo"));
        Path settingsXml = ws.resolve(".yon-devtools/maven/settings.xml");
        Path fakeMvn = ws.resolve("fake-mvn");
        Files.writeString(fakeMvn, "", StandardCharsets.UTF_8);

        Path shimDir = YprCtlMavenResolver.ensureProjectMavenShim(ws, fakeMvn, settingsXml);
        assertEquals(ws.resolve(".yon-devtools/bin"), shimDir);
        assertTrue(Files.isRegularFile(ws.resolve(".yon-devtools/.gitignore")));
        assertFalse(Files.exists(discDir.resolve(".yoncode-bin")));

        // External script directory preserves YPR top-level folders (db/, 0270_iuap_metadata/)
        Path extScripts = ws.resolve("scripts");
        Files.createDirectories(extScripts.resolve("db/mysql"));
        Files.createDirectories(extScripts.resolve("0270_iuap_metadata"));
        Files.writeString(extScripts.resolve("db/mysql/001.sql"), "SELECT 1;", StandardCharsets.UTF_8);
        Files.writeString(extScripts.resolve("0270_iuap_metadata/comp.xml"), "<meta/>", StandardCharsets.UTF_8);

        int synced = YprArtifactCollector.syncExternalScriptSourceToDisc(extScripts, discDir, ws);
        assertEquals(2, synced);
        assertTrue(Files.isRegularFile(discDir.resolve("scripts/db/mysql/001.sql")));
        assertTrue(Files.isRegularFile(discDir.resolve("scripts/0270_iuap_metadata/comp.xml")));

        // Selecting workspace root itself as script directory must be rejected
        org.junit.Assert.assertThrows(
                BusinessException.class,
                () -> YprArtifactCollector.syncExternalScriptSourceToDisc(ws, discDir, ws)
        );
    }

    @Test
    public void detectsFalseZeroExitWhenSpringShellSwallowsErrorAndVerifiesNewTarGzArchives() throws Exception {
        Path outDir = tempFolder.newFolder("ypr-output").toPath();
        Path preExisting = Files.createDirectories(outDir.resolve("Product"))
                .resolve("c-demo_c.5.0.2507_20261210100000.tar.gz");
        Files.writeString(preExisting, "old-baseline-tar-gz", StandardCharsets.UTF_8);

        YprCtlMavenResolver.OutputArchiveSnapshot before = YprCtlMavenResolver.snapshotOutputArchives(outDir);

        // 1. iuap-ypr-ctl v1 exits 0 after throwing inside Spring Shell without producing any new archive -> MUST fail
        YprCtlMavenResolver.YprBuildVerification falseSuccess =
                YprCtlMavenResolver.verifyBuildOutcome(0, outDir, before);
        assertFalse("Exit code 0 without new .tar.gz must be flagged as failure", falseSuccess.getSuccess());
        assertTrue(falseSuccess.getProducedArchives().isEmpty());
        assertTrue(falseSuccess.getFailureReason().contains("未在 output/ 下生成新的 .tar.gz"));

        // 2. Non-zero exit code -> MUST fail even if files exist
        Path newPatch = Files.createDirectories(outDir.resolve("Patch"))
                .resolve("c-demo_modA_c.5.0.2507_20261210100000_QP20261211120000.tar.gz");
        Files.writeString(newPatch, "valid-patch-archive-bytes", StandardCharsets.UTF_8);
        assertFalse(YprCtlMavenResolver.verifyBuildOutcome(1, outDir, before).getSuccess());

        // 3. Exit code 0 with newly created non-empty .tar.gz -> MUST succeed and report the new archive
        YprCtlMavenResolver.YprBuildVerification verified =
                YprCtlMavenResolver.verifyBuildOutcome(0, outDir, before);
        assertTrue(verified.getSuccess());
        assertEquals(1, verified.getProducedArchives().size());
        assertEquals(newPatch.toAbsolutePath().normalize(), verified.getProducedArchives().get(0));
    }

    @Test
    public void prunesUnselectedStagedPackageDirsAndDetectsSimplifyMavenPlugin() throws Exception {
        Path discDir = tempFolder.newFolder("disc-prune").toPath();
        Path pkgDir = Files.createDirectories(discDir.resolve("package"));
        Files.writeString(Files.createDirectories(pkgDir.resolve("i-fi-demo")).resolve("i-fi-demo-module.war"), "war", StandardCharsets.UTF_8);
        Files.writeString(Files.createDirectories(pkgDir.resolve("i-fi-demo-fe")).resolve("i-fi-demo-fe.zip"), "zip", StandardCharsets.UTF_8);
        Files.writeString(Files.createDirectories(pkgDir.resolve("ynf-i-fi-demo")).resolve("ynf-i-fi-demo.zip"), "zip", StandardCharsets.UTF_8);
        Files.writeString(Files.createDirectories(pkgDir.resolve("ext-third-party")).resolve("ext.zip"), "ext", StandardCharsets.UTF_8);

        List<String> workspaceKnown = List.of("i-fi-demo", "i-fi-demo-fe", "ynf-i-fi-demo");

        // Product mode: unchecking workspace modules prunes them while keeping manually placed third-party dirs
        int prunedProduct = YprArtifactCollector.pruneUnselectedPackageDirs(
                discDir,
                List.of("i-fi-demo"),
                workspaceKnown,
                false
        );
        assertEquals(2, prunedProduct);
        assertTrue(Files.isDirectory(pkgDir.resolve("i-fi-demo")));
        assertFalse(Files.exists(pkgDir.resolve("i-fi-demo-fe")));
        assertFalse(Files.exists(pkgDir.resolve("ynf-i-fi-demo")));
        assertTrue(Files.isDirectory(pkgDir.resolve("ext-third-party")));

        // Patch mode (strictSelectedOnly = true): prunes every package/ directory not explicitly selected
        int prunedPatch = YprArtifactCollector.pruneUnselectedPackageDirs(
                discDir,
                List.of("i-fi-demo"),
                workspaceKnown,
                true
        );
        assertEquals(1, prunedPatch);
        assertFalse(Files.exists(pkgDir.resolve("ext-third-party")));
        assertTrue(Files.isDirectory(pkgDir.resolve("i-fi-demo")));

        // Verify yms-module-simplify-maven-plugin detection
        Path simplifyMod = tempFolder.newFolder("simplify-bootstrap").toPath();
        Files.writeString(
                simplifyMod.resolve("pom.xml"),
                "<project><build><plugins><plugin><artifactId>yms-module-simplify-maven-plugin</artifactId></plugin></plugins></build></project>",
                StandardCharsets.UTF_8
        );
        assertTrue(YprArtifactCollector.usesYmsSimplifyPlugin(simplifyMod));

        Path legacyMod = tempFolder.newFolder("legacy-bootstrap").toPath();
        Files.writeString(
                legacyMod.resolve("pom.xml"),
                "<project><build><plugins><plugin><artifactId>yms-module-maven-plugin</artifactId></plugin></plugins></build></project>",
                StandardCharsets.UTF_8
        );
        assertFalse(YprArtifactCollector.usesYmsSimplifyPlugin(legacyMod));
    }

    @Test
    public void rejectsPathTraversalSqlModuleCodesAndIsolatesPatchBuildStagingAndYmsCacheScope() throws Exception {
        Path ws = tempFolder.newFolder("ypr-sec-ws").toPath();
        Path victimOutside = Files.createDirectories(ws.resolve("disks/victim-file-dir"));
        Path victimMarker = Files.writeString(victimOutside.resolve("must-survive.txt"), "safe", StandardCharsets.UTF_8);

        // 1. Malicious module.xml name containing traversal segments must never escape package/
        Path maliciousSqlDir = Files.createDirectories(ws.resolve("bad-scripts"));
        Files.writeString(
                maliciousSqlDir.resolve("module.xml"),
                "<module name=\"../../victim-file-dir\" description=\"bad\"><service_type>sql</service_type></module>",
                StandardCharsets.UTF_8
        );
        Files.writeString(Files.createDirectories(maliciousSqlDir.resolve("db")).resolve("DBDescribe.xml"), "<s/>", StandardCharsets.UTF_8);

        assertEquals(null, BipSqlModuleScanner.detectSqlModuleAt(maliciousSqlDir));
        List<BipSqlModuleScanner.SqlScriptModule> scanned = BipSqlModuleScanner.scanWorkspace(ws);
        assertEquals(1, scanned.size());
        assertEquals("Falls back to safe directory name instead of traversal code", "bad-scripts", scanned.get(0).getModuleCode());

        Path sourceDisc = Files.createDirectories(ws.resolve("disks/c-prod"));
        org.junit.Assert.assertThrows(
                BusinessException.class,
                () -> YprArtifactCollector.stageSqlScriptModules(
                        List.of(new BipSqlModuleScanner.SqlScriptModule("../../victim-file-dir", "bad", maliciousSqlDir)),
                        sourceDisc
                )
        );
        assertTrue("Directory outside package/ must remain untouched", Files.isRegularFile(victimMarker));

        // 2. Patch staging isolation preserves unselected existing artifacts in source disc even if build prunes or fails
        Path srcPkg = Files.createDirectories(sourceDisc.resolve("package"));
        Path existingBeWar = Files.writeString(
                Files.createDirectories(srcPkg.resolve("mod-be")).resolve("mod-be-module.war"),
                "war-v1",
                StandardCharsets.UTF_8
        );
        Path existingFeZip = Files.writeString(
                Files.createDirectories(srcPkg.resolve("mod-fe")).resolve("mod-fe.zip"),
                "fe-zip-v1",
                StandardCharsets.UTF_8
        );
        Path manualCustom = Files.writeString(
                Files.createDirectories(srcPkg.resolve("manual-addon")).resolve("addon.zip"),
                "custom",
                StandardCharsets.UTF_8
        );

        YprProductYamlModel.YprProductConfig cfg = YprProductYamlModel.createPresetDiscConfig("c-prod", "demo_v6");
        cfg.getYmsConfig().setYmsConsoleUrl("https://env-a.example.com");
        cfg.getYmsConfig().setYmsConsoleEnv("dev");
        YprProductYamlModel.saveDiscConfig(sourceDisc, cfg);

        assertTrue(YprArtifactCollector.tryAcquireDiscBuildLock(sourceDisc));
        assertFalse("Concurrent build on the same disc must be blocked", YprArtifactCollector.tryAcquireDiscBuildLock(sourceDisc));
        try {
            Path stagingDisc = YprArtifactCollector.createIsolatedStagingDisc(ws, sourceDisc, cfg, "ephemeral-runtime-sk");
            assertTrue("Ephemeral staging product.yaml receives runtime SK for ypr-ctl",
                    Files.readString(stagingDisc.resolve("product.yaml"), StandardCharsets.UTF_8).contains("ephemeral-runtime-sk"));
            assertFalse("Source disc product.yaml never contains plaintext SK",
                    Files.readString(sourceDisc.resolve("product.yaml"), StandardCharsets.UTF_8).contains("ephemeral-runtime-sk"));

            // Strict patch prune in staging keeps only mod-be
            YprArtifactCollector.pruneUnselectedPackageDirs(
                    stagingDisc,
                    List.of("mod-be"),
                    List.of("mod-be", "mod-fe"),
                    true
            );
            assertFalse(Files.exists(stagingDisc.resolve("package/mod-fe")));
            assertFalse(Files.exists(stagingDisc.resolve("package/manual-addon")));

            // Malicious external SQL module source with traversal module.xml name must be rejected outright
            org.junit.Assert.assertThrows(
                    BusinessException.class,
                    () -> YprArtifactCollector.syncExternalScriptSourceToDisc(
                            maliciousSqlDir,
                            stagingDisc,
                            ws,
                            Set.of("mod-be")
                    )
            );

            // Valid but unselected external SQL module source must NOT sneak back into patch package/
            Path unselectedSqlDir = Files.createDirectories(ws.resolve("extra-unselected-scripts"));
            Files.writeString(
                    unselectedSqlDir.resolve("module.xml"),
                    "<module name=\"extra-unselected-scripts\" description=\"extra\"><service_type>sql</service_type></module>",
                    StandardCharsets.UTF_8
            );
            Files.writeString(Files.createDirectories(unselectedSqlDir.resolve("db")).resolve("DBDescribe.xml"), "<s/>", StandardCharsets.UTF_8);
            int skippedUnselectedSql = YprArtifactCollector.syncExternalScriptSourceToDisc(
                    unselectedSqlDir,
                    stagingDisc,
                    ws,
                    Set.of()
            );
            assertEquals(0, skippedUnselectedSql);
            assertFalse(Files.exists(stagingDisc.resolve("package/extra-unselected-scripts")));

            // Syncing selected staged artifacts back to sourceDisc keeps unselected WAR/ZIP/addon intact!
            // FIRST verify that packaging a frontend ZIP inside stagingDisc does NOT prematurely overwrite a hard-linked sourceDisc ZIP!
            Path feBuildDir = Files.createDirectories(ws.resolve("fe-rebuild/dist"));
            Files.writeString(ws.resolve("fe-rebuild/package.json"), "{\"name\":\"mod-fe\"}", StandardCharsets.UTF_8);
            Files.writeString(feBuildDir.resolve("index.html"), "<html>v2</html>", StandardCharsets.UTF_8);
            Path rebuiltStagingDisc = YprArtifactCollector.createIsolatedStagingDisc(ws, sourceDisc, cfg, "ephemeral-runtime-sk");
            YprArtifactCollector.packageFrontendBuildOutput(feBuildDir.getParent(), "mod-fe", rebuiltStagingDisc);
            assertEquals(
                    "Hard-linked original FE zip in sourceDisc MUST remain untouched before explicit sync!",
                    "fe-zip-v1",
                    Files.readString(existingFeZip, StandardCharsets.UTF_8)
            );

            Files.writeString(stagingDisc.resolve("package/mod-be/mod-be-module.war"), "war-v2", StandardCharsets.UTF_8);
            YprArtifactCollector.syncSelectedStagedArtifactsToSourceDisc(stagingDisc, sourceDisc, List.of("mod-be"), true);
            assertEquals("war-v2", Files.readString(existingBeWar, StandardCharsets.UTF_8));
            assertTrue("Unselected FE zip in source disc must survive patch build!", Files.isRegularFile(existingFeZip));
            assertTrue("Manual addon in source disc must survive patch build!", Files.isRegularFile(manualCustom));

            // Publish archive from staging output back to source disc output
            Path stagedTar = Files.createDirectories(stagingDisc.resolve("output/Patch")).resolve("patch.tar.gz");
            Files.writeString(stagedTar, "tar-bytes", StandardCharsets.UTF_8);
            List<Path> published = YprArtifactCollector.publishProducedArchivesToSourceDisc(
                    List.of(stagedTar), stagingDisc, sourceDisc
            );
            assertEquals(1, published.size());
            assertTrue(Files.isRegularFile(sourceDisc.resolve("output/Patch/patch.tar.gz")));
        } finally {
            YprArtifactCollector.releaseDiscBuildLock(sourceDisc);
        }
        assertTrue("Lock can be acquired again after release", YprArtifactCollector.tryAcquireDiscBuildLock(sourceDisc));
        YprArtifactCollector.releaseDiscBuildLock(sourceDisc);

        // 3. YMS cache scope invalidation across environment / URL switches
        Path ymsApps = Files.createDirectories(sourceDisc.resolve(YprArtifactCollector.LOCAL_YMS_APPS_DIR_REL));
        YprArtifactCollector.writeYmsCacheScopeMeta(ymsApps, "https://env-a.example.com", "dev", "t1");
        Files.writeString(ymsApps.resolve("mod-be.json"), "[{\"treeVo\":{\"env\":\"A\"}}]", StandardCharsets.UTF_8);

        assertTrue(YprArtifactCollector.isYmsAppsCacheScopeCompatible(ymsApps, "https://env-a.example.com", "dev", "t1"));
        assertFalse(YprArtifactCollector.isYmsAppsCacheScopeCompatible(ymsApps, "https://env-b.example.com", "dev", "t1"));
        assertFalse(YprArtifactCollector.isYmsAppsCacheScopeCompatible(ymsApps, "https://env-a.example.com", "prod", "t1"));

        String newScope = YprArtifactCollector.computeYmsCacheScope("https://env-b.example.com", "prod", "t2");
        assertTrue(YprArtifactCollector.invalidateMismatchedYmsAppsCache(ymsApps, newScope));
        assertFalse("Stale cached JSON from previous environment must be purged", Files.exists(ymsApps.resolve("mod-be.json")));
    }

    @Test
    public void preservesPreExistingPackageDbScriptsWhenWorkspaceHasNoDbDescribeAndKeepsStagingRuntimeSecretOnLegacyYmsCleanup() throws Exception {
        Path ws = tempFolder.newFolder("ypr-preserve-db-ws").toPath();
        Path modDir = Files.createDirectories(ws.resolve("i-fi-demo-be/dev-i-fi-demo-bootstrap"));
        com.tanner.bip.yms.YmsWorkspaceScanner.YmsMicroserviceProject ms =
                new com.tanner.bip.yms.YmsWorkspaceScanner.YmsMicroserviceProject(
                        "i-fi-demo",
                        "/",
                        modDir,
                        modDir.getParent()
                );

        // 1. Pre-existing package/i-fi-demo/db/DBDescribe.xml MUST survive when workspace module has no scripts/db/DBDescribe.xml
        Path sourceDisc = Files.createDirectories(ws.resolve("disks/c-prod"));
        Path existingDbDesc = Files.writeString(
                Files.createDirectories(sourceDisc.resolve("package/i-fi-demo/db")).resolve("DBDescribe.xml"),
                "<service><serviceName>i-fi-demo-existing</serviceName></service>",
                StandardCharsets.UTF_8
        );
        YprProductYamlModel.YprProductConfig cfg = YprProductYamlModel.createPresetDiscConfig("c-prod", "demo_v5");
        YprProductYamlModel.saveDiscConfig(sourceDisc, cfg);

        // Legacy setup/yms.json present in source disc before staging
        Files.writeString(
                Files.createDirectories(sourceDisc.resolve("setup")).resolve("yms.json"),
                "{\"legacy\":true}",
                StandardCharsets.UTF_8
        );

        Path stagingDisc = YprArtifactCollector.createIsolatedStagingDisc(ws, sourceDisc, cfg, "runtime-ephemeral-sk-999");
        assertTrue(Files.isRegularFile(stagingDisc.resolve("setup/yms.json")));

        // Backend DB script staging without workspace DBDescribe.xml MUST NOT delete existing staged db scripts
        YprArtifactCollector.stageBackendModulePackageDbScripts(ms, stagingDisc);
        assertTrue("Existing package/<mod>/db/DBDescribe.xml must not be wiped when workspace has no DBDescribe.xml",
                Files.isRegularFile(stagingDisc.resolve("package/i-fi-demo/db/DBDescribe.xml")));

        // Syncing selected module back to sourceDisc also preserves db/DBDescribe.xml!
        YprArtifactCollector.syncSelectedStagedArtifactsToSourceDisc(stagingDisc, sourceDisc, List.of("i-fi-demo"), true);
        assertTrue(Files.isRegularFile(existingDbDesc));
        assertTrue(Files.readString(existingDbDesc, StandardCharsets.UTF_8).contains("i-fi-demo-existing"));

        // 2. Cleaning legacy setup/yms.json inside ephemeral staging disc MUST NOT clear runtime AccessSecret in staging product.yaml!
        com.intellij.openapi.project.Project dummyProject = (com.intellij.openapi.project.Project) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class[]{com.intellij.openapi.project.Project.class},
                (p, m, a) -> null
        );
        YprArtifactCollector.prefetchDiscYmsJson(dummyProject, stagingDisc, List.of(), null);
        assertFalse("Legacy setup/yms.json removed", Files.exists(stagingDisc.resolve("setup/yms.json")));
        assertEquals(
                "Runtime ephemeral AccessSecret in staging product.yaml must survive legacy setup/yms.json cleanup!",
                "runtime-ephemeral-sk-999",
                YprProductYamlModel.loadDiscConfig(stagingDisc).getYmsConfig().getYmsConsoleAccessSecret()
        );

        // 3. When module.xml moduleName ("i-fi-demo") differs from Maven WAR filename ("dev-i-fi-demo-bootstrap-module.war"),
        //    stageBackendWarFile(..., ms.moduleName) stages into package/i-fi-demo/ so patch pruning keeps the newly built WAR!
        Path mismatchedWar = Files.writeString(
                Files.createDirectories(modDir.resolve("target")).resolve("dev-i-fi-demo-bootstrap-module.war"),
                "fresh-war-bytes",
                StandardCharsets.UTF_8
        );
        Path stagedMismatched = YprArtifactCollector.stageBackendWarFile(stagingDisc, mismatchedWar, ms.getModuleName());
        assertEquals(
                stagingDisc.resolve("package/i-fi-demo/dev-i-fi-demo-bootstrap-module.war").toAbsolutePath().normalize(),
                stagedMismatched.toAbsolutePath().normalize()
        );
        YprArtifactCollector.pruneUnselectedPackageDirs(stagingDisc, List.of("i-fi-demo"), List.of("i-fi-demo"), true);
        assertTrue(
                "Newly built WAR with bootstrap filename must survive strict patch pruning under package/<moduleName>/!",
                Files.isRegularFile(stagedMismatched)
        );

        // 4. QP_PATCH baseline staging & same-name archive rebuild isolation:
        //    a) Missing baseline product disc in sourceDisc/output MUST fail fast instead of letting iuap-ypr-ctl
        //       silently skip baseline diffing (UpdateTypeEnums.ADD full package)!
        try {
            YprArtifactCollector.createIsolatedStagingDisc(ws, sourceDisc, cfg, "sk", "26080101");
            fail("Expected BusinessException when QP_PATCH baseline serial 26080101 is absent from sourceDisc/output");
        } catch (BusinessException expected) {
            assertTrue(expected.getMessage().contains("26080101"));
        }

        //    b) Empty Product/ + empty Application/ directory, or baseline declaring an existing module whose
        //       Application/<module>/<version>/**/ypr.xml + resources/ is missing, MUST be rejected!
        YprProductYamlModel.YprProductConfig v6Cfg = YprProductYamlModel.createPresetDiscConfig("c-prod", "demo_v6");
        v6Cfg.setCode("c-prod");
        v6Cfg.setShowVersion("c.6.0.2605");

        Path emptyExploded = Files.createDirectories(sourceDisc.resolve("output/Product/c-prod_c.6.0.2605_26080101"));
        Files.createDirectories(emptyExploded.resolve("Product"));
        Files.createDirectories(emptyExploded.resolve("Application"));
        try {
            YprArtifactCollector.createIsolatedStagingDisc(ws, sourceDisc, v6Cfg, "sk", "26080101", List.of("i-fi-demo"));
            fail("Expected BusinessException when baseline has only empty Product/ and empty Application/ directories!");
        } catch (BusinessException expected) {
            assertTrue(expected.getMessage().contains("ypr.xml"));
        }
        com.tanner.base.YonDevToolsPaths.deleteRecursivelyQuietly(emptyExploded);

        // Baseline Product ypr.xml declares existing module `i-fi-demo` + `other-mod`, where `i-fi-demo` lacks Application dir -> MUST fail!
        Path incompleteBaselineTree = Files.createDirectories(ws.resolve("tmp-incomplete-baseline"));
        Files.writeString(
                Files.createDirectories(incompleteBaselineTree.resolve("Product/c-prod/6.0.2605/26080101/c-prod_6.0.2605_26080101")).resolve("ypr.xml"),
                """
                <ypr>
                  <type>Product</type>
                  <code>c-prod</code>
                  <showVersion>c.6.0.2605</showVersion>
                  <serialNum>26080101</serialNum>
                  <dependencies>
                    <dependency><code>i-fi-demo</code><version>1.0.0</version></dependency>
                    <dependency><code>other-mod</code><version>1.0.0</version></dependency>
                  </dependencies>
                </ypr>
                """,
                StandardCharsets.UTF_8
        );
        Path otherAppInner = Files.createDirectories(incompleteBaselineTree.resolve("Application/other-mod/1.0.0/26080101/other-mod_1.0.0_26080101"));
        Files.writeString(otherAppInner.resolve("ypr.xml"), "<ypr><type>Application</type><code>other-mod</code><version>1.0.0</version></ypr>", StandardCharsets.UTF_8);
        Files.writeString(Files.createDirectories(otherAppInner.resolve("resources")).resolve("app.war"), "war-bytes", StandardCharsets.UTF_8);
        Path existingSourceArchive = sourceDisc.resolve("output/Product/c-prod_c.6.0.2605.26080101.tar.gz");
        YprDiscArchiveNormalizer.writeDirectoryToTarGz(
                incompleteBaselineTree,
                "c-prod_c.6.0.2605.26080101",
                existingSourceArchive
        );
        try {
            YprArtifactCollector.createIsolatedStagingDisc(ws, sourceDisc, v6Cfg, "sk", "26080101", List.of("i-fi-demo"));
            fail("Expected BusinessException when declared existing module i-fi-demo is missing from baseline Application/");
        } catch (BusinessException expected) {
            assertTrue(expected.getMessage().contains("i-fi-demo"));
        }

        //    c) Materialize a complete normalized Product baseline archive (with V6 dot-delimited naming & 1.0.0 app version)
        //       and verify QP_PATCH unpacks it, validates Product & Application metadata, bridges to iuap-ypr-ctl's exact
        //       `Application/<module>/e35b7bf8/**/ypr.xml` lookup path, and isolates staging output from sourceDisc/output!
        Path baselineBuildTree = Files.createDirectories(ws.resolve("tmp-baseline-tree"));
        Files.writeString(
                Files.createDirectories(baselineBuildTree.resolve("Product/c-prod/6.0.2605/26080101/c-prod_6.0.2605_26080101")).resolve("ypr.xml"),
                """
                <ypr>
                  <type>Product</type>
                  <code>c-prod</code>
                  <showVersion>c.6.0.2605</showVersion>
                  <serialNum>26080101</serialNum>
                  <dependencies>
                    <dependency><code>i-fi-demo</code><version>1.0.0</version></dependency>
                  </dependencies>
                </ypr>
                """,
                StandardCharsets.UTF_8
        );
        Path demoAppInner = Files.createDirectories(baselineBuildTree.resolve("Application/i-fi-demo/1.0.0/26080101/i-fi-demo_1.0.0_26080101"));
        Files.writeString(
                demoAppInner.resolve("ypr.xml"),
                "<ypr><type>Application</type><code>i-fi-demo</code><archetype>yms</archetype><version>1.0.0</version></ypr>",
                StandardCharsets.UTF_8
        );
        Files.writeString(
                Files.createDirectories(demoAppInner.resolve("resources")).resolve("marker.txt"),
                "baseline-v1-bytes",
                StandardCharsets.UTF_8
        );
        YprDiscArchiveNormalizer.writeDirectoryToTarGz(
                baselineBuildTree,
                "c-prod_c.6.0.2605.26080101",
                existingSourceArchive
        );
        byte[] originalArchiveBytes = Files.readAllBytes(existingSourceArchive);

        Path productStaging = YprArtifactCollector.createIsolatedStagingDisc(ws, sourceDisc, v6Cfg, "sk");
        assertFalse("PRODUCT_DISC staging output/ must start completely empty",
                Files.exists(productStaging.resolve("output/Product")));

        Path patchStaging = YprArtifactCollector.createIsolatedStagingDisc(
                ws, sourceDisc, v6Cfg, "sk", "26080101", List.of("i-fi-demo")
        );
        Path expectedBaselineApp = patchStaging.resolve(
                "output/Product/c-prod_c.6.0.2605_26080101/Application/i-fi-demo/1.0.0/26080101/i-fi-demo_1.0.0_26080101/resources/marker.txt"
        );
        assertTrue("QP_PATCH staging must expose baseline at Application/<mod>/<declaredVersion>/**/resources",
                Files.isRegularFile(expectedBaselineApp));
        assertEquals("baseline-v1-bytes", Files.readString(expectedBaselineApp, StandardCharsets.UTF_8));
        assertTrue("QP_PATCH staging output/ must not carry pre-existing .tar.gz archives into snapshotOutputArchives",
                YprCtlMavenResolver.snapshotOutputArchives(patchStaging.resolve("output")).getFiles().isEmpty());

        // Simulate same-name archive truncation inside staging output/ during a failed or cancelled rebuild
        Path sameNameStagingTar = patchStaging.resolve("output/Product/c-prod_c.6.0.2605.26080101.tar.gz");
        try (var truncatingOut = Files.newOutputStream(sameNameStagingTar)) {
            truncatingOut.write("corrupt-partial".getBytes(StandardCharsets.UTF_8));
        }
        assertArrayEquals(
                "In-place write/truncation in staging output/ must never corrupt sourceDisc/output/ archive!",
                originalArchiveBytes,
                Files.readAllBytes(existingSourceArchive)
        );

        // 5. Stopped or detached YPR console builds MUST NEVER pass verifyBuildOutcome even if exitCode == 0 and a partial .tar.gz exists!
        YprCtlMavenResolver.OutputArchiveSnapshot emptyBefore = new YprCtlMavenResolver.OutputArchiveSnapshot(java.util.Collections.emptyMap());
        assertFalse(
                "Detached build process (exitCode=0) must not publish partial archives",
                YprCtlMavenResolver.verifyBuildOutcome(
                        0,
                        patchStaging.resolve("output"),
                        emptyBefore,
                        com.tanner.bip.deps.BipProcessConsoleRunner.TerminationKind.DETACHED
                ).getSuccess()
        );
        assertFalse(
                "Stopped build process must not publish partial archives",
                YprCtlMavenResolver.verifyBuildOutcome(
                        0,
                        patchStaging.resolve("output"),
                        emptyBefore,
                        com.tanner.bip.deps.BipProcessConsoleRunner.TerminationKind.STOPPED
                ).getSuccess()
        );
        assertTrue(
                "Normal exitCode=0 with newly produced archive succeeds",
                YprCtlMavenResolver.verifyBuildOutcome(
                        0,
                        patchStaging.resolve("output"),
                        emptyBefore,
                        com.tanner.bip.deps.BipProcessConsoleRunner.TerminationKind.NORMAL
                ).getSuccess()
        );

        // 6. Cancelling post-processing normalization/publish MUST abort before overwriting sourceDisc/output or package/!
        Path stagedNewPatch = Files.createDirectories(patchStaging.resolve("output/Patch")).resolve("qp-test.tar.gz");
        YprDiscArchiveNormalizer.writeDirectoryToTarGz(baselineBuildTree, "qp-test", stagedNewPatch);
        Files.writeString(
                Files.createDirectories(patchStaging.resolve("package/i-fi-demo")).resolve("new-uncommitted.war"),
                "should-not-be-published-on-cancel",
                StandardCharsets.UTF_8
        );
        com.intellij.openapi.progress.ProgressIndicator canceledIndicator =
                (com.intellij.openapi.progress.ProgressIndicator) java.lang.reflect.Proxy.newProxyInstance(
                        getClass().getClassLoader(),
                        new Class[]{com.intellij.openapi.progress.ProgressIndicator.class},
                        (proxy, method, args) -> {
                            String m = method.getName();
                            if ("checkCanceled".equals(m)) {
                                throw new com.intellij.openapi.progress.ProcessCanceledException();
                            }
                            if ("isCanceled".equals(m)) {
                                return true;
                            }
                            if (method.getReturnType() == boolean.class) return false;
                            if (method.getReturnType() == double.class) return 0.0;
                            return null;
                        }
                );
        try {
            YprArtifactCollector.normalizeAndPublishStagedBuild(
                    List.of(stagedNewPatch),
                    patchStaging,
                    sourceDisc,
                    List.of("i-fi-demo"),
                    canceledIndicator,
                    true
            );
            fail("Expected ProcessCanceledException when post-processing indicator is cancelled before publish!");
        } catch (com.intellij.openapi.progress.ProcessCanceledException expected) {
            // expected
        }
        assertFalse("Cancelled post-processing must NOT publish archive into sourceDisc/output!",
                Files.exists(sourceDisc.resolve("output/Patch/qp-test.tar.gz")));
        assertFalse("Cancelled post-processing must NOT overwrite sourceDisc/package/<module>!",
                Files.exists(sourceDisc.resolve("package/i-fi-demo/new-uncommitted.war")));
        assertArrayEquals("Existing baseline archive in sourceDisc/output must remain intact on cancel!",
                originalArchiveBytes, Files.readAllBytes(existingSourceArchive));
    }

    @Test
    public void rollsBackEntireArchiveAndModuleBatchOnMidPublishFailure() throws Exception {
        Path staging = tempFolder.newFolder("ypr-tx-staging").toPath();
        Path source = tempFolder.newFolder("ypr-tx-source").toPath();

        // 1. Archive batch rollback: a.tar.gz replaced, then b.tar.gz blocked by a non-empty directory -> a.tar.gz must roll back to old A
        Path stagingOut = Files.createDirectories(staging.resolve("output/Product"));
        Path sourceOut = Files.createDirectories(source.resolve("output/Product"));
        Path stagedA = Files.writeString(stagingOut.resolve("a.tar.gz"), "new-A", StandardCharsets.UTF_8);
        Path stagedB = Files.writeString(stagingOut.resolve("b.tar.gz"), "new-B", StandardCharsets.UTF_8);
        Path existingA = Files.writeString(sourceOut.resolve("a.tar.gz"), "old-A", StandardCharsets.UTF_8);
        Path blockingDirB = Files.createDirectories(sourceOut.resolve("b.tar.gz"));
        Files.writeString(blockingDirB.resolve("blocker.txt"), "occupied", StandardCharsets.UTF_8);

        org.junit.Assert.assertThrows(
                BusinessException.class,
                () -> YprArtifactCollector.publishProducedArchivesToSourceDisc(
                        List.of(stagedA, stagedB),
                        staging,
                        source
                )
        );
        assertEquals("First archive must roll back to old-A when second archive move fails",
                "old-A", Files.readString(existingA, StandardCharsets.UTF_8));
        assertTrue("Blocking directory must stay intact", Files.isRegularFile(blockingDirB.resolve("blocker.txt")));

        // 2. Module batch rollback: mod1 replaces cleanly, mod2 target is occupied by a regular file -> mod1 must roll back!
        Path stagedMod1 = Files.createDirectories(staging.resolve("package/mod1"));
        Files.writeString(stagedMod1.resolve("app.war"), "new-mod1", StandardCharsets.UTF_8);
        Path stagedMod2 = Files.createDirectories(staging.resolve("package/mod2"));
        Files.writeString(stagedMod2.resolve("app.war"), "new-mod2", StandardCharsets.UTF_8);

        Path sourceMod1 = Files.createDirectories(source.resolve("package/mod1"));
        Files.writeString(sourceMod1.resolve("app.war"), "old-mod1", StandardCharsets.UTF_8);
        Path sourceMod2Blocker = Files.writeString(source.resolve("package/mod2"), "file-blocks-dir", StandardCharsets.UTF_8);

        org.junit.Assert.assertThrows(
                BusinessException.class,
                () -> YprArtifactCollector.syncSelectedStagedArtifactsToSourceDisc(
                        staging,
                        source,
                        List.of("mod1", "mod2"),
                        false
                )
        );
        assertEquals("mod1 must roll back to old-mod1 when mod2 fails",
                "old-mod1", Files.readString(sourceMod1.resolve("app.war"), StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(sourceMod2Blocker));
    }

    @Test
    public void preservesEnabledExternalDependenciesInProductDiscAndIgnoresDsStoreOnlyFrontendDir() throws Exception {
        // P2-11: Product disc keeps enabled external dependency `platform` while pruning unchecked workspace module & disabled external dep
        Path discDir = tempFolder.newFolder("disc-ext-deps").toPath();
        Path pkgDir = Files.createDirectories(discDir.resolve("package"));
        Files.writeString(Files.createDirectories(pkgDir.resolve("backend")).resolve("backend-module.war"), "be", StandardCharsets.UTF_8);
        Files.writeString(Files.createDirectories(pkgDir.resolve("fe-unchecked")).resolve("fe.zip"), "fe", StandardCharsets.UTF_8);
        Files.writeString(Files.createDirectories(pkgDir.resolve("platform")).resolve("platform-module.war"), "plat", StandardCharsets.UTF_8);
        Files.writeString(Files.createDirectories(pkgDir.resolve("disabled-ext")).resolve("dis.war"), "dis", StandardCharsets.UTF_8);

        YprProductYamlModel.YprDependencyItem depBe = new YprProductYamlModel.YprDependencyItem();
        depBe.setCode("backend");
        depBe.setInstallFlag(true);
        YprProductYamlModel.YprDependencyItem depPlatform = new YprProductYamlModel.YprDependencyItem();
        depPlatform.setCode("platform");
        depPlatform.setInstallFlag(true);
        YprProductYamlModel.YprDependencyItem depDisabled = new YprProductYamlModel.YprDependencyItem();
        depDisabled.setCode("disabled-ext");
        depDisabled.setInstallFlag(false);

        Set<String> prunable = YprArtifactCollector.computePrunableProductDiscModules(
                List.of("backend", "fe-unchecked"),
                List.of(depBe, depPlatform, depDisabled)
        );
        YprArtifactCollector.pruneUnselectedPackageDirs(discDir, List.of("backend"), prunable, false);
        assertTrue("Selected backend stays", Files.isRegularFile(pkgDir.resolve("backend/backend-module.war")));
        assertTrue("Enabled external dependency platform MUST be preserved", Files.isRegularFile(pkgDir.resolve("platform/platform-module.war")));
        assertFalse("Unchecked workspace module pruned", Files.exists(pkgDir.resolve("fe-unchecked")));
        assertFalse("Explicitly disabled external dependency pruned", Files.exists(pkgDir.resolve("disabled-ext")));

        // Empty workspace in Product mode must NOT wipe enabled external dependencies either
        YprArtifactCollector.pruneUnselectedPackageDirs(discDir, List.of(), Set.of(), false);
        assertTrue("Enabled external dependency survives empty workspace prune", Files.isRegularFile(pkgDir.resolve("platform/platform-module.war")));

        // P2-12: yonyoucloud-buildproduct containing ONLY .DS_Store must be skipped in favor of dist/app.js
        Path feDir = tempFolder.newFolder("fe-dsstore").toPath();
        Files.writeString(Files.createDirectories(feDir.resolve("yonyoucloud-buildproduct")).resolve(".DS_Store"), "mac-junk", StandardCharsets.UTF_8);
        Files.writeString(Files.createDirectories(feDir.resolve("dist")).resolve("app.js"), "console.log('ok');", StandardCharsets.UTF_8);

        Path feZip = YprArtifactCollector.packageFrontendBuildOutput(feDir, "demo-fe", discDir, "demo");
        boolean foundAppJs = false;
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(feZip.toFile())) {
            var entries = zf.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                assertFalse("ZIP must never include .DS_Store", name.endsWith(".DS_Store"));
                if (name.endsWith("/app.js")) {
                    foundAppJs = true;
                }
            }
        }
        assertTrue("Frontend ZIP must contain dist/app.js instead of empty yonyoucloud-buildproduct", foundAppJs);

        // If ONLY .DS_Store exists across all candidate dirs, packaging must fail cleanly
        Path emptyFeDir = tempFolder.newFolder("fe-dsstore-only").toPath();
        Files.writeString(Files.createDirectories(emptyFeDir.resolve("yonyoucloud-buildproduct")).resolve(".DS_Store"), "mac-junk", StandardCharsets.UTF_8);
        org.junit.Assert.assertThrows(
                BusinessException.class,
                () -> YprArtifactCollector.packageFrontendBuildOutput(emptyFeDir, "empty-fe", discDir, "empty")
        );
    }

    @Test
    public void preservesRelativeScriptSymlinksAndReportsCurrentItemRestoreFailures() throws Exception {
        // R8: Updating scripts/demo/new.sql must preserve unrelated relative symlink scripts/local/alias.sql -> common.sql
        Path staging = tempFolder.newFolder("ypr-symlink-staging").toPath();
        Path source = tempFolder.newFolder("ypr-symlink-source").toPath();

        Path localScripts = Files.createDirectories(source.resolve("scripts/local"));
        Path commonSql = Files.writeString(localScripts.resolve("common.sql"), "SELECT 'v1';", StandardCharsets.UTF_8);
        Path aliasLink = localScripts.resolve("alias.sql");
        Files.createSymbolicLink(aliasLink, java.nio.file.Paths.get("common.sql"));

        Path newStagedScript = Files.createDirectories(staging.resolve("scripts/demo")).resolve("new.sql");
        Files.writeString(newStagedScript, "SELECT 'new';", StandardCharsets.UTF_8);

        YprArtifactCollector.syncSelectedStagedArtifactsToSourceDisc(staging, source, List.of(), true);

        Path syncedAlias = source.resolve("scripts/local/alias.sql");
        assertTrue("Unrelated relative symlink must remain a symlink after scripts sync", Files.isSymbolicLink(syncedAlias));
        assertEquals(java.nio.file.Paths.get("common.sql"), Files.readSymbolicLink(syncedAlias));
        Files.writeString(commonSql, "SELECT 'v2';", StandardCharsets.UTF_8);
        assertEquals("Updates to common.sql must stay visible through alias.sql symlink",
                "SELECT 'v2';", Files.readString(syncedAlias, StandardCharsets.UTF_8));
        assertEquals("SELECT 'new';", Files.readString(source.resolve("scripts/demo/new.sql"), StandardCharsets.UTF_8));

        // R9: When current item move fails AND immediate restore of its backup also fails, BusinessException MUST report the backup path!
        Path txDir = tempFolder.newFolder("ypr-r9-double-fault").toPath();
        Path target = Files.writeString(txDir.resolve("a.tar.gz"), "old-a", StandardCharsets.UTF_8);
        Path stagedTmp = Files.writeString(txDir.resolve(".a.tar.gz.tmp"), "new-a", StandardCharsets.UTF_8);

        YprArtifactCollector.BatchFsOps doubleFaultOps = new YprArtifactCollector.BatchFsOps() {
            private int moveCalls = 0;

            @Override
            public void move(Path src, Path dst) {
                moveCalls++;
                if (moveCalls == 1) {
                    // 1st move: target -> backup succeeds
                    try {
                        Files.move(src, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    } catch (java.io.IOException e) {
                        throw new RuntimeException(e);
                    }
                } else if (moveCalls == 2) {
                    // 2nd move: stagedTmp -> target fails
                    throw new RuntimeException("simulated commit move failure");
                } else {
                    // 3rd move: rollback backup -> target ALSO fails!
                    throw new RuntimeException("simulated restore failure");
                }
            }

            @Override
            public boolean deleteTree(Path t) {
                return YprArtifactCollector.BatchFsOps.Companion.getDEFAULT().deleteTree(t);
            }
        };

        try {
            YprArtifactCollector.INSTANCE.commitBatchReplacementsAtomically$yon_devtools(
                    List.of(new YprArtifactCollector.StagedReplacement(stagedTmp, target, false)),
                    doubleFaultOps
            );
            fail("Expected BusinessException on double-fault commit + restore failure");
        } catch (BusinessException expected) {
            assertTrue("Must report rollback failure rather than claiming full rollback: " + expected.getMessage(),
                    expected.getMessage().contains("批量回滚部分失败"));
            assertTrue("Must surface preserved .bak path for manual recovery: " + expected.getMessage(),
                    expected.getMessage().contains(".a.tar.gz.bak-"));
        }
    }

    @Test
    public void rejectsTwoManifestEmptyProductDiscWhilePreservingOldPublishedDiscAndAllowingValidDeltaPatch() throws Exception {
        Path root = tempFolder.newFolder("ypr-two-manifests").toPath();
        Path disc = root.resolve("staging");
        Path published = root.resolve("published");
        Path existingArchive = Files.createDirectories(published.resolve("output/Product"))
                .resolve("existing-good.tar.gz");
        byte[] existingBytes = "original-published-disc-bytes".getBytes(StandardCharsets.UTF_8);
        Files.write(existingArchive, existingBytes);

        // 1. Only Product/ypr.xml and Application/app/.../ypr.xml (no WAR/resources/SQL) -> REJECTED!
        Path src = root.resolve("raw");
        Path prodXml = src.resolve("Product/c-bad/10405002507/20261212100000/c-bad_10405002507_20261212100000/ypr.xml");
        Files.createDirectories(prodXml.getParent());
        Files.writeString(
                prodXml,
                "<ypr><type>Product</type><code>c-bad</code><name>empty</name><showVersion>c.5.0.2507</showVersion>" +
                        "<version>10405002507</version><serialNum>20261212100000</serialNum>" +
                        "<dependencies><dependency><type>Application</type><code>app</code></dependency></dependencies></ypr>",
                StandardCharsets.UTF_8
        );
        Path appXml = src.resolve("Application/app/1/2/app_1_2/ypr.xml");
        Files.createDirectories(appXml.getParent());
        Files.writeString(
                appXml,
                "<ypr><type>Application</type><code>app</code><name>app</name><version>1</version><serialNum>2</serialNum></ypr>",
                StandardCharsets.UTF_8
        );
        Path tar = Files.createDirectories(disc.resolve("output/Product")).resolve("demo.tar.gz");
        YprDiscArchiveNormalizer.writeDirectoryToTarGz(src, "demo", tar);

        try {
            YprArtifactCollector.normalizeAndPublishStagedBuild(
                    List.of(tar), disc, published, List.of("app"), null, false
            );
            fail("Two-manifest archive with zero business payload must be rejected");
        } catch (Exception expected) {
            assertTrue("Expected BusinessException: " + expected, expected instanceof BusinessException);
            assertTrue(expected.getMessage().contains("元数据") || expected.getMessage().contains("缺少"));
        }
        assertArrayEquals("Existing published archive bytes must remain untouched", existingBytes, Files.readAllBytes(existingArchive));
        try (var stream = Files.list(published.resolve("output/Product"))) {
            assertEquals("No new archive should be published on failure", 1L, stream.count());
        }

        // 2. Valid delta Patch archive containing actual business resource -> ALLOWED!
        Path patchSrc = root.resolve("raw-patch");
        Path patchXml = patchSrc.resolve("Patch/p-demo/1/2/p-demo_1_2/ypr.xml");
        Files.createDirectories(patchXml.getParent());
        Files.writeString(
                patchXml,
                "<ypr><type>Patch</type><code>p-demo</code><productCode>c-demo</productCode><name>patch</name>" +
                        "<showVersion>c.5.0.2507</showVersion><version>1</version><serialNum>2</serialNum></ypr>",
                StandardCharsets.UTF_8
        );
        Path deltaFile = patchSrc.resolve("Application/app/1/2/app_1_2/resources/patch.sql");
        Files.createDirectories(deltaFile.getParent());
        Files.writeString(deltaFile, "UPDATE t_demo SET v=1;", StandardCharsets.UTF_8);
        Path patchTar = Files.createDirectories(disc.resolve("output/Patch")).resolve("p-demo_1_2.tar.gz");
        YprDiscArchiveNormalizer.writeDirectoryToTarGz(patchSrc, "p-demo_1_2", patchTar);

        List<Path> publishedPatches = YprArtifactCollector.normalizeAndPublishStagedBuild(
                List.of(patchTar), disc, published, List.of("app"), null, false
        );
        assertEquals(1, publishedPatches.size());
        assertTrue(Files.isRegularFile(publishedPatches.get(0)));
    }

    @Test
    public void resolvesRequestedV2KernelVersionFromCacheOrDownloadAndFailsFastWhenOffline() throws Exception {
        Path localRepo = tempFolder.newFolder("m2-kernel-test").toPath();
        Path v2Target = YprCtlMavenResolver.computeLocalRepoJarPath(localRepo, "2.0.0-RELEASE", YprCtlMavenResolver.ARTIFACT_ID_V2);

        // 1. Empty cache -> downloads requested v2
        java.util.List<String> attempted = new java.util.ArrayList<>();
        Path resolvedEmpty = YprCtlMavenResolver.resolveYprCtlJarFromRepo(localRepo, "2.0.0-RELEASE", (cand, expected) -> {
            attempted.add(cand.getCoordinates());
            try {
                writeMinimalValidV2KernelJar(expected, cand.getVersion());
                return new kotlin.Pair<>(true, "ok");
            } catch (Exception e) {
                return new kotlin.Pair<>(false, e.getMessage());
            }
        });
        assertEquals(v2Target, resolvedEmpty);
        assertEquals(List.of("com.yonyou.iuap:iuap-ypr-ctl-v2:2.0.0-RELEASE"), attempted);

        // 2. Cached requested v2 -> returns immediately without downloading
        attempted.clear();
        Path resolvedCached = YprCtlMavenResolver.resolveYprCtlJarFromRepo(localRepo, "2.0.0-RELEASE", (cand, expected) -> {
            attempted.add(cand.getCoordinates());
            return new kotlin.Pair<>(false, "should not be called");
        });
        assertEquals(v2Target, resolvedCached);
        assertTrue(attempted.isEmpty());

        // 3. Offline when requested v2 is absent and download fails -> throws clear BusinessException
        Files.deleteIfExists(v2Target);
        try {
            YprCtlMavenResolver.resolveYprCtlJarFromRepo(localRepo, "2.0.0-RELEASE", (cand, expected) ->
                    new kotlin.Pair<>(false, "offline network error"));
            fail("Must throw BusinessException when requested v2 kernel cannot be downloaded");
        } catch (BusinessException expected) {
            assertTrue(expected.getMessage().contains("iuap-ypr-ctl-v2:2.0.0-RELEASE"));
        }
    }

    @Test
    public void corruptedCachedOrDownloadedV2KernelJarIsPurgedAndRejected() throws Exception {
        Path localRepo = tempFolder.newFolder("m2-kernel-corrupt-test").toPath();
        Path v2Target = YprCtlMavenResolver.computeLocalRepoJarPath(localRepo, "2.0.0-RELEASE", YprCtlMavenResolver.ARTIFACT_ID_V2);
        Files.createDirectories(v2Target.getParent());
        Files.writeString(v2Target, "<html>502 Bad Gateway</html>", StandardCharsets.UTF_8);

        // 1. Corrupted cached file must trigger re-download and succeed when fresh valid v2 JAR is fetched
        java.util.concurrent.atomic.AtomicInteger downloadCalls = new java.util.concurrent.atomic.AtomicInteger();
        Path resolved = YprCtlMavenResolver.resolveYprCtlJarFromRepo(localRepo, "2.0.0-RELEASE", (cand, expected) -> {
            downloadCalls.incrementAndGet();
            try {
                writeMinimalValidV2KernelJar(expected, cand.getVersion());
                return new kotlin.Pair<>(true, "ok");
            } catch (Exception e) {
                return new kotlin.Pair<>(false, e.getMessage());
            }
        });
        assertEquals(1, downloadCalls.get());
        assertEquals(v2Target, resolved);
        assertTrue(YprCtlMavenResolver.inspectYprCtlJar(resolved).getValidV2Jar());

        // 2. If re-downloaded JAR is ALSO corrupted, it must be deleted and rejected with BusinessException
        Files.writeString(v2Target, "", StandardCharsets.UTF_8);
        try {
            YprCtlMavenResolver.resolveYprCtlJarFromRepo(localRepo, "2.0.0-RELEASE", (cand, expected) -> {
                try {
                    Files.writeString(expected, "not-a-jar-proxy-error", StandardCharsets.UTF_8);
                    return new kotlin.Pair<>(true, "ok");
                } catch (Exception e) {
                    return new kotlin.Pair<>(false, e.getMessage());
                }
            });
            fail("Expected BusinessException when downloaded v2 kernel JAR is corrupted");
        } catch (BusinessException expected) {
            assertTrue(expected.getMessage().contains("校验失败"));
            assertFalse("Corrupted downloaded JAR must be cleaned from local cache", Files.exists(v2Target));
        }
    }

    @Test
    public void emptyScriptsSubdirDoesNotShadowPopulatedDbDirWhenStagingSqlModules() throws Exception {
        Path ws = tempFolder.newFolder("sql-shadow-ws").toPath();
        Path modDir = Files.createDirectories(ws.resolve("demo-app-scripts"));
        Files.writeString(
                modDir.resolve("module.xml"),
                "<module name=\"demo-app-scripts\" description=\"demo\"><service_type>sql</service_type></module>",
                StandardCharsets.UTF_8
        );
        // Empty scripts/ (with only .gitkeep) alongside populated db/
        Path emptyScripts = Files.createDirectories(modDir.resolve("scripts"));
        Files.writeString(emptyScripts.resolve(".gitkeep"), "", StandardCharsets.UTF_8);
        Path dbDir = Files.createDirectories(modDir.resolve("db/patch"));
        Files.writeString(modDir.resolve("db/DBDescribe.xml"), "<service/>", StandardCharsets.UTF_8);
        Files.writeString(dbDir.resolve("001_init.sql"), "CREATE TABLE t_demo(id INT);", StandardCharsets.UTF_8);

        Path discDir = Files.createDirectories(ws.resolve("disks/c-demo"));
        int copied = YprArtifactCollector.stageSqlScriptModules(
                List.of(new com.tanner.bip.ypr.BipSqlModuleScanner.SqlScriptModule("demo-app-scripts", "demo", modDir)),
                discDir
        );

        assertTrue("Expected SQL files from db/ to be staged", copied >= 2);
        assertTrue(Files.isRegularFile(discDir.resolve("package/demo-app-scripts/db/demo-app-scripts/db/DBDescribe.xml")));
        assertTrue(Files.isRegularFile(discDir.resolve("package/demo-app-scripts/db/demo-app-scripts/db/patch/001_init.sql")));
    }

    @Test
    public void gitkeepPlaceholderInBuildProductDoesNotShadowPopulatedDistDir() throws Exception {
        Path ws = tempFolder.newFolder("fe-gitkeep-shadow-ws").toPath();
        Path feDir = Files.createDirectories(ws.resolve("demo-fe"));
        Path buildProductDir = Files.createDirectories(feDir.resolve("yonyoucloud-buildproduct"));
        Path gitkeep = Files.writeString(buildProductDir.resolve(".gitkeep"), "", StandardCharsets.UTF_8);
        Path distDir = Files.createDirectories(feDir.resolve("dist"));
        Path indexHtml = Files.writeString(distDir.resolve("index.html"), "<html><body>ok</body></html>", StandardCharsets.UTF_8);

        assertFalse(".gitkeep must not be treated as a valid frontend payload file",
                YprArtifactCollector.INSTANCE.isValidFrontendPayloadFile$yon_devtools(gitkeep));
        assertTrue("index.html must be treated as a valid frontend payload file",
                YprArtifactCollector.INSTANCE.isValidFrontendPayloadFile$yon_devtools(indexHtml));

        Path discDir = Files.createDirectories(ws.resolve("disks/c-demo"));
        Path zipPath = YprArtifactCollector.packageFrontendBuildOutput(feDir, "demo-fe", discDir, "udm");
        assertTrue(Files.isRegularFile(zipPath));
        boolean foundIndexHtml = false;
        boolean foundGitkeep = false;
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(zipPath.toFile())) {
            java.util.Enumeration<? extends java.util.zip.ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (name.endsWith("/index.html")) foundIndexHtml = true;
                if (name.endsWith(".gitkeep")) foundGitkeep = true;
            }
        }
        assertTrue("Frontend ZIP must package real dist/index.html rather than yonyoucloud-buildproduct/.gitkeep", foundIndexHtml);
        assertFalse("Frontend ZIP must not include .gitkeep placeholder", foundGitkeep);
    }

    @Test
    public void defaultKernelFallsBackToPublicV1SnapshotWhenV2IsUnavailableAndSupportsExplicitV1() throws Exception {
        Path localRepo = tempFolder.newFolder("m2-kernel-v1-fallback-test").toPath();
        Path v1Target = YprCtlMavenResolver.computeLocalRepoJarPath(
                localRepo,
                YprCtlMavenResolver.DEFAULT_V1_VERSION,
                YprCtlMavenResolver.ARTIFACT_ID_V1
        );

        // 1. Default version (1.0.0-RELEASE) with v2 absent -> tries v2 then falls back to downloading v1 1.0-SNAPSHOT
        java.util.List<String> attempted = new java.util.ArrayList<>();
        Path resolvedFallback = YprCtlMavenResolver.resolveYprCtlJarFromRepo(
                localRepo,
                com.tanner.bip.config.BipProjectSettings.DEFAULT_YPR_CTL_VERSION,
                (cand, expected) -> {
                    attempted.add(cand.getCoordinates());
                    if (YprCtlMavenResolver.ARTIFACT_ID_V1.equals(cand.getArtifactId())) {
                        try {
                            writeMinimalValidV1KernelJar(expected, cand.getVersion());
                            return new kotlin.Pair<>(true, "ok");
                        } catch (Exception e) {
                            return new kotlin.Pair<>(false, e.getMessage());
                        }
                    }
                    return new kotlin.Pair<>(false, "404 v2 not found");
                }
        );
        assertEquals(v1Target, resolvedFallback);
        assertEquals(
                List.of(
                        "com.yonyou.iuap:iuap-ypr-ctl-v2:1.0.0-RELEASE",
                        "com.yonyou.iuap:iuap-ypr-ctl:1.0-SNAPSHOT"
                ),
                attempted
        );
        assertTrue(YprCtlMavenResolver.isLegacyV1YprCtlJar(resolvedFallback));

        // 2. Default version with v1 already cached -> tries v2 download, then reuses cached v1 without re-downloading v1
        attempted.clear();
        Path resolvedCachedFallback = YprCtlMavenResolver.resolveYprCtlJarFromRepo(
                localRepo,
                "",
                (cand, expected) -> {
                    attempted.add(cand.getCoordinates());
                    return new kotlin.Pair<>(false, "404");
                }
        );
        assertEquals(v1Target, resolvedCachedFallback);
        assertEquals(List.of("com.yonyou.iuap:iuap-ypr-ctl-v2:1.0.0-RELEASE"), attempted);

        // 3. Explicit 1.0-SNAPSHOT with v1 cached -> returns immediately with zero download attempts
        attempted.clear();
        Path resolvedExplicitV1 = YprCtlMavenResolver.resolveYprCtlJarFromRepo(
                localRepo,
                "1.0-SNAPSHOT",
                (cand, expected) -> {
                    attempted.add(cand.getCoordinates());
                    return new kotlin.Pair<>(false, "should not download");
                }
        );
        assertEquals(v1Target, resolvedExplicitV1);
        assertTrue(attempted.isEmpty());
    }

    @Test
    public void legacyV1CliArgumentsStagingPropertiesAndSqlZipLayoutWorkTogether() throws Exception {
        Path ws = tempFolder.newFolder("v1-staging-ws").toPath();
        Path settingsXml = ws.resolve(".yon-devtools/maven/settings.xml");
        YprCtlMavenResolver.YprCtlRequest productReq = new YprCtlMavenResolver.YprCtlRequest(
                YprCtlMavenResolver.YprBuildMode.PRODUCT_DISC,
                ws.resolve("disks/qsjk_bipv5"),
                settingsXml,
                List.of("i-fi-fi-qsjk"),
                "",
                "",
                null,
                "qsjk_bipv5",
                "qsjk_bipv5",
                "EMERGENCY",
                "c.5.0.2507"
        );
        assertEquals(List.of("product"), YprCtlMavenResolver.buildCliArguments(productReq, true));

        YprCtlMavenResolver.YprCtlRequest patchReq = new YprCtlMavenResolver.YprCtlRequest(
                YprCtlMavenResolver.YprBuildMode.QP_PATCH,
                ws.resolve("disks/qsjk_bipv5"),
                settingsXml,
                List.of("i-fi-fi-qsjk"),
                "20260401120000",
                "",
                null,
                "qsjk_bipv5",
                "qsjk_bipv5",
                "EMERGENCY",
                "c.5.0.2507"
        );
        assertEquals(
                List.of("patch", "--baseline-product-serialNum", "20260401120000"),
                YprCtlMavenResolver.buildCliArguments(patchReq, true)
        );

        // Isolated staging with legacyV1Jar=true writes application.properties alongside product.yaml
        Path sourceDisc = Files.createDirectories(ws.resolve("disks/qsjk_bipv5"));
        YprProductYamlModel.YprProductConfig cfg = YprProductYamlModel.createPresetDiscConfig("qsjk_bipv5", "qsjk_bipv5");
        cfg.setShowVersion("c.5.0.2507");
        cfg.getYmsConfig().setYmsConsoleUrl("http://10.16.53.50");
        cfg.getYmsConfig().setYmsConsoleEnv("dev");
        cfg.getYmsConfig().setYmsConsoleAccessKey("ak-demo");
        YprProductYamlModel.saveDiscConfig(sourceDisc, cfg);

        Path stagingDisc = YprArtifactCollector.createIsolatedStagingDisc(
                ws,
                sourceDisc,
                cfg,
                "runtime-sk-secret",
                "",
                List.of("i-fi-fi-qsjk"),
                true
        );
        Path appProps = stagingDisc.resolve(YprProductYamlModel.LEGACY_APP_PROPERTIES_FILE_NAME);
        assertTrue("v1 staging must write application.properties", Files.isRegularFile(appProps));
        assertFalse("source disc must stay clean without application.properties",
                Files.exists(sourceDisc.resolve(YprProductYamlModel.LEGACY_APP_PROPERTIES_FILE_NAME)));
        String propsText = Files.readString(appProps, StandardCharsets.UTF_8);
        assertTrue(propsText.contains("productCode=qsjk_bipv5"));
        assertTrue(propsText.contains("majorVersion=5"));
        assertTrue(propsText.contains("version=0.2507"));
        assertTrue(propsText.contains("innerCode=10405002507"));
        assertFalse("v1 application.properties must omit yms.console.url when localYmsJsonPath is absent",
                propsText.contains("yms.console.url="));
        assertFalse("v1 application.properties must not leak runtime accessSecret",
                propsText.contains("runtime-sk-secret"));

        // v1 SQL module staging packages module.xml inside <code >.zip and places db scripts directly under package/<code>/db/
        Path sqlModDir = Files.createDirectories(ws.resolve("demo-sql-scripts"));
        Files.writeString(
                sqlModDir.resolve("module.xml"),
                "<module name=\"demo-sql-scripts\" description=\"sql\"><service_type>sql</service_type></module>",
                StandardCharsets.UTF_8
        );
        Path sqlDbDir = Files.createDirectories(sqlModDir.resolve("scripts/db/init"));
        Files.writeString(sqlModDir.resolve("scripts/db/DBDescribe.xml"), "<service/>", StandardCharsets.UTF_8);
        Files.writeString(sqlDbDir.resolve("001.sql"), "SELECT 1;", StandardCharsets.UTF_8);

        int copied = YprArtifactCollector.stageSqlScriptModules(
                List.of(new com.tanner.bip.ypr.BipSqlModuleScanner.SqlScriptModule("demo-sql-scripts", "sql", sqlModDir)),
                stagingDisc,
                true
        );
        assertTrue(copied >= 2);
        Path sqlZip = stagingDisc.resolve("package/demo-sql-scripts/demo-sql-scripts.zip");
        assertTrue("v1 SQL staging must produce <code>.zip", Files.isRegularFile(sqlZip));
        assertTrue(Files.isRegularFile(stagingDisc.resolve("package/demo-sql-scripts/db/DBDescribe.xml")));
        assertTrue(Files.isRegularFile(stagingDisc.resolve("package/demo-sql-scripts/db/init/001.sql")));
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(sqlZip.toFile())) {
            assertTrue("v1 SQL zip must contain module.xml", zf.getEntry("module.xml") != null);
        }
    }

    private static void writeMinimalValidV1KernelJar(Path targetJar, String version) throws Exception {
        Files.createDirectories(targetJar.getParent());
        java.util.jar.Manifest manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue("Main-Class", "org.springframework.boot.loader.JarLauncher");
        manifest.getMainAttributes().putValue("Start-Class", "com.yonyou.iuap.ymscloud.ypr.CommandClientApplication");
        manifest.getMainAttributes().putValue("Implementation-Title", YprCtlMavenResolver.ARTIFACT_ID_V1);
        manifest.getMainAttributes().putValue("Implementation-Version", version);
        try (java.util.jar.JarOutputStream jos = new java.util.jar.JarOutputStream(Files.newOutputStream(targetJar), manifest)) {
            jos.putNextEntry(new java.util.jar.JarEntry("META-INF/maven/com.yonyou.iuap/iuap-ypr-ctl/pom.properties"));
            jos.write(("version=" + version + "\n").getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
    }

    private static void writeMinimalValidV2KernelJar(Path targetJar, String version) throws Exception {
        Files.createDirectories(targetJar.getParent());
        java.util.jar.Manifest manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue("Main-Class", "com.yonyou.iuap.ypr.YprCtlApplication");
        try (java.util.jar.JarOutputStream jos = new java.util.jar.JarOutputStream(Files.newOutputStream(targetJar), manifest)) {
            jos.putNextEntry(new java.util.jar.JarEntry("META-INF/maven/com.yonyou.iuap/iuap-ypr-ctl-v2/pom.properties"));
            jos.write(("version=" + version + "\n").getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
    }
}
