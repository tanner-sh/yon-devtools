package com.tanner.bip.yms;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.tanner.base.BusinessException;
import kotlin.Pair;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;

public class YmsConfigSyncServiceTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void extractsAndOverlaysLocalIpNodeMapping() throws Exception {
        String apiResp = """
                {
                  "code": 200,
                  "message": "ok",
                  "data": {
                    "yonbip-fi-erm": {
                      "context": "/old-ctx",
                      "ip_nodes": ["10.99.0.1:30080"],
                      "extra": "keep"
                    },
                    "iuap-auth": {
                      "context": "/iuap-auth",
                      "ip_nodes": ["10.99.0.2:30080"]
                    }
                  }
                }
                """;
        JsonObject base = YmsConfigSyncService.extractIpNodeMappingData(apiResp);
        JsonObject patched = YmsConfigSyncService.applyLocalModuleMappings(
                base,
                Collections.singletonList(new RdbgaCodec.RdbgaItem("yonbip-fi-erm", "/yonbip-fi-erm", "192.168.3.8", 62871))
        );

        JsonObject erm = patched.getAsJsonObject("yonbip-fi-erm");
        Assert.assertEquals("/yonbip-fi-erm", erm.get("context").getAsString());
        Assert.assertEquals("192.168.3.8:62871", erm.getAsJsonArray("ip_nodes").get(0).getAsString());
        Assert.assertEquals("keep", erm.get("extra").getAsString());

        JsonObject auth = patched.getAsJsonObject("iuap-auth");
        Assert.assertEquals("10.99.0.2:30080", auth.getAsJsonArray("ip_nodes").get(0).getAsString());
    }

    @Test
    public void parsesConsoleConfigAndMergesLocalOverrides() throws Exception {
        String rawConsole = """
                {
                  "yms_middleware.json": {
                    "redis": { "host": "10.0.0.5" },
                    "objectStorage.clients": {
                      "remote_bucket": { "pool": "oss" }
                    }
                  },
                  "module_config.json": { "app": "demo" },
                  "non_json_meta": "ignored"
                }
                """;
        Map<String, JsonElement> parsed = YmsConfigSyncService.parseConsoleConfigResponse(rawConsole);
        Assert.assertEquals(2, parsed.size());
        Assert.assertTrue(parsed.containsKey("yms_middleware.json"));
        Assert.assertTrue(parsed.containsKey("module_config.json"));

        Path configDir = Files.createDirectories(temp.getRoot().toPath().resolve("config"));
        Files.writeString(
                configDir.resolve("yms_middleware.json"),
                parsed.get("yms_middleware.json").toString(),
                StandardCharsets.UTF_8
        );

        Path overrideDir = Files.createDirectories(temp.getRoot().toPath().resolve(".idea/yms-local-config"));
        Files.writeString(
                overrideDir.resolve("yms_middleware.json"),
                """
                {
                  "objectStorage.clients": {
                    "local_logicStorage": { "pool": "local-file-storage" }
                  }
                }
                """,
                StandardCharsets.UTF_8
        );

        YmsConfigSyncService.mergeLocalOverrideDirectory(overrideDir, configDir);
        JsonObject merged = JsonParser.parseString(
                Files.readString(configDir.resolve("yms_middleware.json"), StandardCharsets.UTF_8)
        ).getAsJsonObject();

        Assert.assertEquals("10.0.0.5", merged.getAsJsonObject("redis").get("host").getAsString());
        JsonObject clients = merged.getAsJsonObject("objectStorage.clients");
        Assert.assertTrue(clients.has("remote_bucket"));
        Assert.assertEquals("local-file-storage", clients.getAsJsonObject("local_logicStorage").get("pool").getAsString());
    }

    @Test
    public void parsesYmsModuleXmlAttributes() {
        String xml = "<module name=\"yonbip-fi-erm\" context=\"/yonbip-fi-erm\"><ymsjar/></module>";
        Pair<String, String> info = YmsWorkspaceScanner.parseModuleXmlString(xml);
        Assert.assertNotNull(info);
        Assert.assertEquals("yonbip-fi-erm", info.getFirst());
        Assert.assertEquals("/yonbip-fi-erm", info.getSecond());
    }

    @Test
    public void scansYmsSimplifyPluginBootstrapModuleNameAndRootContextWithoutModuleXml() throws Exception {
        Path ws = temp.newFolder("be-simplify-ws").toPath();
        Path beParent = Files.createDirectories(ws.resolve("i-fi-demo-be"));
        Files.writeString(
                beParent.resolve("pom.xml"),
                "<project><packaging>pom</packaging><artifactId>i-fi-demo</artifactId><version>1.0.0</version></project>",
                StandardCharsets.UTF_8
        );

        Path bootstrapDir = Files.createDirectories(beParent.resolve("dev-i-fi-demo-bootstrap"));
        Files.writeString(
                bootstrapDir.resolve("pom.xml"),
                """
                <project>
                  <parent><artifactId>i-fi-demo</artifactId><version>1.0.0</version></parent>
                  <artifactId>i-fi-demo-bootstrap</artifactId>
                  <packaging>war</packaging>
                  <build>
                    <plugins>
                      <plugin>
                        <groupId>com.yonyou.iuap</groupId>
                        <artifactId>yms-module-simplify-maven-plugin</artifactId>
                        <configuration>
                          <moduleName>i-fi-demo</moduleName>
                          <contextPath>/</contextPath>
                        </configuration>
                      </plugin>
                    </plugins>
                  </build>
                </project>
                """,
                StandardCharsets.UTF_8
        );

        YmsWorkspaceScanner.WorkspaceScanResult scan = YmsWorkspaceScanner.scan(ws, 5);
        Assert.assertEquals(1, scan.getMicroservices().size());
        YmsWorkspaceScanner.YmsMicroserviceProject ms = scan.getMicroservices().get(0);
        Assert.assertEquals("i-fi-demo", ms.getModuleName());
        Assert.assertEquals("/", ms.getContextPath());
        Assert.assertEquals(beParent, ms.getRootParentPomDir());
    }

    @Test
    public void offlineIpNodeMappingUsesCleanRemoteSnapshotAndStripsStaleLocalRoutesOnLegacyFallback() throws Exception {
        Path configDir = Files.createDirectories(temp.newFolder("yms-offline-cfg").toPath());

        // 1. Legacy fallback (before .ip_node_mapping.remote.json existed): strips stale local 192.168.3.8:62871 routes
        Files.writeString(
                configDir.resolve("ip_node_mapping.json"),
                """
                {
                  "mod-previously-checked": {
                    "context": "/mod-prev",
                    "ip_nodes": ["192.168.3.8:62871"]
                  },
                  "iuap-auth": {
                    "context": "/iuap-auth",
                    "ip_nodes": ["10.99.0.2:30080"]
                  }
                }
                """,
                StandardCharsets.UTF_8
        );
        JsonObject legacyBase = YmsConfigSyncService.resolveOfflineBaseIpNodeMapping(configDir, "192.168.3.8", 62871);
        Assert.assertNotNull(legacyBase);
        Assert.assertFalse("Unchecked module with stale local route must be stripped on legacy fallback",
                legacyBase.has("mod-previously-checked"));
        Assert.assertTrue(legacyBase.has("iuap-auth"));

        // 2. Clean remote snapshot (.ip_node_mapping.remote.json) restores remote cluster IP when module is unchecked!
        Files.writeString(
                configDir.resolve(".ip_node_mapping.remote.json"),
                """
                {
                  "mod-previously-checked": {
                    "context": "/mod-prev",
                    "ip_nodes": ["10.88.0.15:30080"]
                  },
                  "mod-currently-checked": {
                    "context": "/mod-curr",
                    "ip_nodes": ["10.88.0.16:30080"]
                  }
                }
                """,
                StandardCharsets.UTF_8
        );
        JsonObject snapshotBase = YmsConfigSyncService.resolveOfflineBaseIpNodeMapping(configDir, "192.168.3.8", 62871);
        Assert.assertNotNull(snapshotBase);
        JsonObject reapplied = YmsConfigSyncService.applyLocalModuleMappings(
                snapshotBase,
                Collections.singletonList(new RdbgaCodec.RdbgaItem("mod-currently-checked", "/mod-curr", "192.168.3.8", 62871))
        );
        Assert.assertEquals(
                "Unchecked module must revert to remote cluster node rather than keeping stale local IP",
                "10.88.0.15:30080",
                reapplied.getAsJsonObject("mod-previously-checked").getAsJsonArray("ip_nodes").get(0).getAsString()
        );
        Assert.assertEquals(
                "192.168.3.8:62871",
                reapplied.getAsJsonObject("mod-currently-checked").getAsJsonArray("ip_nodes").get(0).getAsString()
        );

        // 3. Scope-bound remote snapshot rejects cross-environment reuse when origin or envCode changes,
        //    and writeRemoteIpNodeMappingSnapshot alone MUST NOT prematurely stamp .ip_node_mapping.scope onto an older ip_node_mapping.json!
        Path scopedDir = Files.createDirectories(temp.newFolder("yms-scoped-cfg").toPath());
        JsonObject envAData = JsonParser.parseString("{\"iuap-auth\":{\"context\":\"/iuap-auth\",\"ip_nodes\":[\"10.1.0.1:30080\"]}}").getAsJsonObject();
        YmsConfigSyncService.writeRemoteIpNodeMappingSnapshot(scopedDir, "https://env-a.yonyoucloud.com", "dev", envAData);
        Assert.assertFalse(
                "Remote snapshot write must not prematurely write .ip_node_mapping.scope before ip_node_mapping.json is committed!",
                Files.exists(scopedDir.resolve(".ip_node_mapping.scope"))
        );

        Assert.assertNotNull(YmsConfigSyncService.resolveOfflineBaseIpNodeMapping(
                scopedDir, "192.168.3.8", 62871, "https://env-a.yonyoucloud.com/", "dev"
        ));
        Assert.assertNull(
                "Switching platform origin must not reuse old environment snapshot!",
                YmsConfigSyncService.resolveOfflineBaseIpNodeMapping(
                        scopedDir, "192.168.3.8", 62871, "https://env-b.yonyoucloud.com", "dev"
                )
        );
        Assert.assertNull(
                "Switching envCode must not reuse old environment snapshot!",
                YmsConfigSyncService.resolveOfflineBaseIpNodeMapping(
                        scopedDir, "192.168.3.8", 62871, "https://env-a.yonyoucloud.com", "prod"
                )
        );

        // Commit scoped ip_node_mapping.json for env-a|dev via writeScopedIpNodeMapping
        JsonObject envARoute = JsonParser.parseString("{\"valid-route\":{\"context\":\"/valid\",\"ip_nodes\":[\"10.2.0.5:30080\"]}}").getAsJsonObject();
        YmsConfigSyncService.writeScopedIpNodeMapping(scopedDir, "https://env-a.yonyoucloud.com", "dev", envARoute);

        // Simulate env-b remote snapshot written, followed by a failure BEFORE ip_node_mapping.json is updated, and then snapshot corruption:
        // ip_node_mapping.json on disk still belongs to env-a|dev and MUST keep env-a's scope marker rather than being mislabeled as env-b!
        JsonObject envBRemote = JsonParser.parseString("{\"env-b-route\":{\"context\":\"/b\",\"ip_nodes\":[\"10.9.0.1:30080\"]}}").getAsJsonObject();
        YmsConfigSyncService.writeRemoteIpNodeMappingSnapshot(scopedDir, "https://env-b.yonyoucloud.com", "dev", envBRemote);
        Files.writeString(scopedDir.resolve(".ip_node_mapping.remote.json"), "{corrupted-json", StandardCharsets.UTF_8);
        Assert.assertNull(
                "Old env-a ip_node_mapping.json must NOT carry env-b's scope marker if route commit did not happen!",
                YmsConfigSyncService.resolveOfflineBaseIpNodeMapping(
                        scopedDir, "192.168.3.8", 62871, "https://env-b.yonyoucloud.com", "dev"
                )
        );

        // Corrupt snapshot file on disk falls back to valid ip_node_mapping.json ONLY when companion scope matches expected environment (env-a|dev)!
        JsonObject recovered = YmsConfigSyncService.resolveOfflineBaseIpNodeMapping(
                scopedDir, "192.168.3.8", 62871, "https://env-a.yonyoucloud.com", "dev"
        );
        Assert.assertNotNull(recovered);
        Assert.assertTrue("Valid ip_node_mapping.json in verified same scope must recover when snapshot JSON is corrupted",
                recovered.has("valid-route"));

        // Switching environment while snapshot is corrupt or missing MUST NOT reuse old environment's ip_node_mapping.json!
        Assert.assertNull(
                "Corrupt snapshot must not allow cross-environment fallback to ip_node_mapping.json!",
                YmsConfigSyncService.resolveOfflineBaseIpNodeMapping(
                        scopedDir, "192.168.3.8", 62871, "https://env-b.yonyoucloud.com", "dev"
                )
        );
        Assert.assertNull(
                "Corrupt snapshot must not allow cross-envCode fallback to ip_node_mapping.json!",
                YmsConfigSyncService.resolveOfflineBaseIpNodeMapping(
                        scopedDir, "192.168.3.8", 62871, "https://env-a.yonyoucloud.com", "prod"
                )
        );

        // Legacy unscoped directory (only ip_node_mapping.json, no snapshot and no .ip_node_mapping.scope) MUST return null when caller specifies expected scope
        Path legacyUnscopedDir = Files.createDirectories(temp.newFolder("yms-legacy-unscoped-only").toPath());
        Files.writeString(
                legacyUnscopedDir.resolve("ip_node_mapping.json"),
                "{\"stale-route\":{\"context\":\"/stale\",\"ip_nodes\":[\"10.9.9.9:30080\"]}}",
                StandardCharsets.UTF_8
        );
        Assert.assertNull(
                "Unscoped legacy ip_node_mapping.json must be rejected when caller requires a specific environment scope!",
                YmsConfigSyncService.resolveOfflineBaseIpNodeMapping(
                        legacyUnscopedDir, "192.168.3.8", 62871, "https://env-a.yonyoucloud.com", "dev"
                )
        );

        // If BOTH snapshot and ip_node_mapping.json are corrupt, return null rather than {}
        Files.writeString(scopedDir.resolve("ip_node_mapping.json"), "{also-corrupted", StandardCharsets.UTF_8);
        Assert.assertNull(YmsConfigSyncService.resolveOfflineBaseIpNodeMapping(
                scopedDir, "192.168.3.8", 62871, "https://env-a.yonyoucloud.com", "dev"
        ));
    }

    @Test
    public void preservesExistingEndpointAndCustomCertificatesOnPartialTrustStoreRefresh() throws Exception {
        Path jdkCacerts = Path.of(System.getProperty("java.home"), "lib/security/cacerts");
        java.security.KeyStore jdkKs = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType());
        try (var in = Files.newInputStream(jdkCacerts)) {
            jdkKs.load(in, "changeit".toCharArray());
        }
        java.util.List<java.security.cert.X509Certificate> sampleCerts = new java.util.ArrayList<>();
        var aliases = jdkKs.aliases();
        while (aliases.hasMoreElements() && sampleCerts.size() < 4) {
            String alias = aliases.nextElement();
            var cert = jdkKs.getCertificate(alias);
            if (cert instanceof java.security.cert.X509Certificate x509) {
                sampleCerts.add(x509);
            }
        }
        Assert.assertTrue("Need sample X509 certificates from JDK cacerts", sampleCerts.size() >= 4);

        java.security.KeyStore existingTarget = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType());
        existingTarget.load(null, "changeit".toCharArray());
        existingTarget.setCertificateEntry("yonbip-workbench.internal-8443-0", sampleCerts.get(0));
        existingTarget.setCertificateEntry("yonbip-ymscloud.internal-9443-0", sampleCerts.get(1));
        existingTarget.setCertificateEntry("custom-enterprise-root-ca", sampleCerts.get(2));

        java.security.KeyStore refreshedTarget = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType());
        refreshedTarget.load(null, "changeit".toCharArray());

        // Simulate partial refresh: workbench.internal succeeds with a rotated cert (sampleCerts[3]),
        // while ymscloud.internal fails handshake (returns empty list)
        boolean importedLive = YmsTrustStoreUtil.mergeRefreshedCertificatesIntoKeyStore(
                refreshedTarget,
                existingTarget,
                java.util.List.of("https://workbench.internal:8443", "https://ymscloud.internal:9443"),
                (host, port) -> "workbench.internal".equals(host)
                        ? java.util.List.of(sampleCerts.get(3))
                        : java.util.List.of()
        );
        Assert.assertTrue(importedLive);
        Assert.assertEquals(
                "Reachable endpoint gets its newly rotated certificate",
                sampleCerts.get(3),
                refreshedTarget.getCertificate("yonbip-workbench.internal-8443-0")
        );
        Assert.assertEquals(
                "Unreachable endpoint retains its previously trusted private certificate!",
                sampleCerts.get(1),
                refreshedTarget.getCertificate("yonbip-ymscloud.internal-9443-0")
        );
        Assert.assertEquals(
                "Manually imported custom enterprise CA in ymsHome/cacerts is preserved",
                sampleCerts.get(2),
                refreshedTarget.getCertificate("custom-enterprise-root-ca")
        );
    }

    @Test
    public void rejectsMixedEnvironmentConsoleAndRouteConfigBundles() throws Exception {
        Path configDir = Files.createDirectories(temp.newFolder("yms-bundle-scope").toPath());
        Map<String, JsonElement> envAConsole = YmsConfigSyncService.parseConsoleConfigResponse("""
                {
                  "module_config.json": {"env": "A"},
                  "yms_middleware.json": {"redis": "env-a-redis"},
                  "yonbip_config.json": {"tenant": "env-a"}
                }
                """);
        JsonObject envARoute = JsonParser.parseString("{\"iuap-auth\":{\"context\":\"/iuap-auth\",\"ip_nodes\":[\"10.1.0.1:30080\"]}}").getAsJsonObject();

        YmsConfigSyncService.writeScopedConsoleConfigs(configDir, "https://env-a.yonyoucloud.com", "dev", envAConsole);
        YmsConfigSyncService.writeScopedIpNodeMapping(configDir, "https://env-a.yonyoucloud.com", "dev", envARoute);

        Assert.assertTrue(YmsConfigSyncService.hasScopedRequiredCachedConfigs(configDir, "https://env-a.yonyoucloud.com/", "dev"));
        Assert.assertFalse("Console config offline fallback must reject different origin!",
                YmsConfigSyncService.hasScopedRequiredCachedConfigs(configDir, "https://env-b.yonyoucloud.com", "dev"));
        Assert.assertFalse("Console config offline fallback must reject different envCode!",
                YmsConfigSyncService.hasScopedRequiredCachedConfigs(configDir, "https://env-a.yonyoucloud.com", "prod"));

        // Consistent bundle for env-a|dev passes pre-launch verification
        YmsConfigSyncService.verifyConfigBundleScope(configDir, "https://env-a.yonyoucloud.com", "dev", true);

        // Mixed bundle: route updated to env-b|dev while console middleware files still belong to env-a|dev -> MUST fail!
        JsonObject envBRoute = JsonParser.parseString("{\"iuap-auth\":{\"context\":\"/iuap-auth\",\"ip_nodes\":[\"10.2.0.1:30080\"]}}").getAsJsonObject();
        YmsConfigSyncService.writeScopedIpNodeMapping(configDir, "https://env-b.yonyoucloud.com", "dev", envBRoute);
        try {
            YmsConfigSyncService.verifyConfigBundleScope(configDir, "https://env-b.yonyoucloud.com", "dev", false);
            Assert.fail("Expected BusinessException when ip_node_mapping is env-b but console middleware configs are env-a");
        } catch (BusinessException expected) {
            Assert.assertTrue(expected.getMessage().contains("不一致"));
        }

        // Unscoped legacy console files (missing .yms_console_config.scope) must also be rejected for scoped launches
        Files.deleteIfExists(configDir.resolve(".yms_console_config.scope"));
        Assert.assertFalse(YmsConfigSyncService.hasScopedRequiredCachedConfigs(configDir, "https://env-b.yonyoucloud.com", "dev"));
        try {
            YmsConfigSyncService.verifyConfigBundleScope(configDir, "https://env-b.yonyoucloud.com", "dev", true);
            Assert.fail("Expected BusinessException when console configs have no scope marker");
        } catch (BusinessException expected) {
            Assert.assertTrue(expected.getMessage().contains("不一致"));
        }
    }

    @Test
    public void rejectsPartialConsoleConfigUpdatePreservingPreviousCompleteBundleAndPurgesStaleManagedFilesOnFullSwitch() throws Exception {
        Path configDir = Files.createDirectories(temp.newFolder("yms-atomic-console-switch").toPath());
        Map<String, JsonElement> envAFull = YmsConfigSyncService.parseConsoleConfigResponse("""
                {
                  "module_config.json": {"env": "A"},
                  "yms_middleware.json": {"redis": "env-a-redis"},
                  "yonbip_config.json": {"tenant": "env-a"},
                  "extra_env_a_only.json": {"legacy": true}
                }
                """);
        YmsConfigSyncService.writeScopedConsoleConfigs(configDir, "https://env-a.yonyoucloud.com", "dev", envAFull);
        Assert.assertTrue(Files.isRegularFile(configDir.resolve("extra_env_a_only.json")));

        // Partial response for env-b (missing yms_middleware.json) MUST throw BusinessException and keep env-a's complete files + scope intact!
        Map<String, JsonElement> envBPartial = YmsConfigSyncService.parseConsoleConfigResponse("""
                {
                  "module_config.json": {"env": "B"},
                  "yonbip_config.json": {"tenant": "env-b"},
                  "yms_middleware.json": null
                }
                """);
        try {
            YmsConfigSyncService.writeScopedConsoleConfigs(configDir, "https://env-b.yonyoucloud.com", "dev", envBPartial);
            Assert.fail("Expected BusinessException when console response is missing yms_middleware.json");
        } catch (BusinessException expected) {
            Assert.assertTrue(expected.getMessage().contains("yms_middleware.json"));
        }

        Assert.assertTrue("Previous env-a scope must remain intact after rejected partial update!",
                YmsConfigSyncService.hasScopedRequiredCachedConfigs(configDir, "https://env-a.yonyoucloud.com", "dev"));
        Assert.assertFalse("New env-b scope must NOT be stamped after partial update!",
                YmsConfigSyncService.hasScopedRequiredCachedConfigs(configDir, "https://env-b.yonyoucloud.com", "dev"));
        Assert.assertTrue(Files.readString(configDir.resolve("module_config.json"), StandardCharsets.UTF_8).contains("\"A\""));
        Assert.assertTrue(Files.readString(configDir.resolve("yms_middleware.json"), StandardCharsets.UTF_8).contains("env-a-redis"));

        // Full valid response for env-b switches atomically and purges env-a-only console JSON files
        Map<String, JsonElement> envBFull = YmsConfigSyncService.parseConsoleConfigResponse("""
                {
                  "module_config.json": {"env": "B"},
                  "yms_middleware.json": {"redis": "env-b-redis"},
                  "yonbip_config.json": {"tenant": "env-b"}
                }
                """);
        YmsConfigSyncService.writeScopedConsoleConfigs(configDir, "https://env-b.yonyoucloud.com", "dev", envBFull);
        Assert.assertTrue(YmsConfigSyncService.hasScopedRequiredCachedConfigs(configDir, "https://env-b.yonyoucloud.com", "dev"));
        Assert.assertFalse(YmsConfigSyncService.hasScopedRequiredCachedConfigs(configDir, "https://env-a.yonyoucloud.com", "dev"));
        Assert.assertFalse("Stale env-a-only console file must be purged on full env-b switch",
                Files.exists(configDir.resolve("extra_env_a_only.json")));
        Assert.assertTrue(Files.readString(configDir.resolve("yms_middleware.json"), StandardCharsets.UTF_8).contains("env-b-redis"));
    }

    @Test
    public void preservesCustomSubdirectoriesAndEmptyDirsAcrossConsoleConfigSync() throws Exception {
        Path configDir = Files.createDirectories(temp.newFolder("yms-custom-tree").toPath().resolve("config"));
        Files.writeString(configDir.resolve("user.txt"), "top-level-custom", StandardCharsets.UTF_8);
        Path nestedDir = Files.createDirectories(configDir.resolve("custom/deep"));
        Files.writeString(nestedDir.resolve("sample.conf"), "k=v\n", StandardCharsets.UTF_8);
        Path emptySubDir = Files.createDirectories(configDir.resolve("custom/empty-dir"));
        Assert.assertTrue(Files.isDirectory(emptySubDir));

        Map<String, JsonElement> envAFull = YmsConfigSyncService.parseConsoleConfigResponse("""
                {
                  "module_config.json": {"env": "A"},
                  "yms_middleware.json": {"redis": "a"},
                  "yonbip_config.json": {"tenant": "a"},
                  "stale_only_a.json": {"x": 1}
                }
                """);
        YmsConfigSyncService.writeScopedConsoleConfigs(configDir, "https://env-a.yonyoucloud.com", "dev", envAFull);

        Assert.assertEquals("top-level-custom", Files.readString(configDir.resolve("user.txt"), StandardCharsets.UTF_8));
        Assert.assertEquals("k=v\n", Files.readString(configDir.resolve("custom/deep/sample.conf"), StandardCharsets.UTF_8));
        Assert.assertTrue(Files.isDirectory(configDir.resolve("custom/empty-dir")));
        Assert.assertTrue(Files.isRegularFile(configDir.resolve("stale_only_a.json")));

        // Switch environment -> stale managed JSON purged, custom subtree still intact
        Map<String, JsonElement> envBFull = YmsConfigSyncService.parseConsoleConfigResponse("""
                {
                  "module_config.json": {"env": "B"},
                  "yms_middleware.json": {"redis": "b"},
                  "yonbip_config.json": {"tenant": "b"}
                }
                """);
        YmsConfigSyncService.writeScopedConsoleConfigs(configDir, "https://env-b.yonyoucloud.com", "test", envBFull);

        Assert.assertFalse(Files.exists(configDir.resolve("stale_only_a.json")));
        Assert.assertEquals("top-level-custom", Files.readString(configDir.resolve("user.txt"), StandardCharsets.UTF_8));
        Assert.assertEquals("k=v\n", Files.readString(configDir.resolve("custom/deep/sample.conf"), StandardCharsets.UTF_8));
        Assert.assertTrue(Files.isDirectory(configDir.resolve("custom/empty-dir")));

        // Symlink inside config directory must abort swap safely without deleting original config tree
        Path externalTarget = temp.newFile("outside-secret.txt").toPath();
        Files.writeString(externalTarget, "secret", StandardCharsets.UTF_8);
        Files.createSymbolicLink(configDir.resolve("custom/link.txt"), externalTarget);
        try {
            YmsConfigSyncService.writeScopedConsoleConfigs(configDir, "https://env-a.yonyoucloud.com", "dev", envAFull);
            Assert.fail("Expected BusinessException when symlink is present in config directory");
        } catch (BusinessException expected) {
            Assert.assertTrue(expected.getMessage().contains("符号链接"));
        }
        Assert.assertTrue("Original env-b config must survive aborted swap",
                YmsConfigSyncService.hasScopedRequiredCachedConfigs(configDir, "https://env-b.yonyoucloud.com", "test"));
        Assert.assertEquals("k=v\n", Files.readString(configDir.resolve("custom/deep/sample.conf"), StandardCharsets.UTF_8));
    }

    @Test
    public void rejectsEmptyTruncatedOrNonContainerCachedCoreConfigsInPreLaunchCheck() throws Exception {
        Path configDir = Files.createDirectories(temp.newFolder("yms-corrupt-cache").toPath().resolve("config"));
        JsonObject route = JsonParser.parseString("{\"modA\":{\"context\":\"/modA\",\"ip_nodes\":[\"127.0.0.1:62871\"]}}").getAsJsonObject();
        YmsConfigSyncService.writeScopedIpNodeMapping(configDir, "https://env-a.yonyoucloud.com", "dev", route);
        Map<String, JsonElement> validConsole = YmsConfigSyncService.parseConsoleConfigResponse("""
                {
                  "module_config.json": {"env": "dev"},
                  "yms_middleware.json": {"redis": "ok"},
                  "yonbip_config.json": {"tenant": "t1"}
                }
                """);
        YmsConfigSyncService.writeScopedConsoleConfigs(configDir, "https://env-a.yonyoucloud.com", "dev", validConsole);

        // Baseline valid cache passes both checks
        Assert.assertTrue(YmsConfigSyncService.hasScopedRequiredCachedConfigs(configDir, "https://env-a.yonyoucloud.com", "dev"));
        YmsConfigSyncService.verifyConfigBundleScope(configDir, "https://env-a.yonyoucloud.com", "dev", true);

        // 1. Empty module_config.json -> MUST fail both checks
        Files.writeString(configDir.resolve("module_config.json"), "", StandardCharsets.UTF_8);
        Assert.assertFalse(YmsConfigSyncService.hasScopedRequiredCachedConfigs(configDir, "https://env-a.yonyoucloud.com", "dev"));
        try {
            YmsConfigSyncService.verifyConfigBundleScope(configDir, "https://env-a.yonyoucloud.com", "dev", true);
            Assert.fail("Expected BusinessException for empty module_config.json");
        } catch (BusinessException expected) {
            Assert.assertTrue(expected.getMessage().contains("module_config.json"));
        }

        // Restore module_config.json, truncate yms_middleware.json -> MUST fail
        Files.writeString(configDir.resolve("module_config.json"), "{\"env\":\"dev\"}", StandardCharsets.UTF_8);
        Files.writeString(configDir.resolve("yms_middleware.json"), "{\"redis\":", StandardCharsets.UTF_8);
        Assert.assertFalse(YmsConfigSyncService.hasScopedRequiredCachedConfigs(configDir, "https://env-a.yonyoucloud.com", "dev"));
        try {
            YmsConfigSyncService.verifyConfigBundleScope(configDir, "https://env-a.yonyoucloud.com", "dev", true);
            Assert.fail("Expected BusinessException for truncated yms_middleware.json");
        } catch (BusinessException expected) {
            Assert.assertTrue(expected.getMessage().contains("yms_middleware.json"));
        }

        // Restore yms_middleware.json, put wrong JSON primitive type in yonbip_config.json -> MUST fail
        Files.writeString(configDir.resolve("yms_middleware.json"), "{\"redis\":\"ok\"}", StandardCharsets.UTF_8);
        Files.writeString(configDir.resolve("yonbip_config.json"), "\"just-a-string\"", StandardCharsets.UTF_8);
        Assert.assertFalse(YmsConfigSyncService.hasScopedRequiredCachedConfigs(configDir, "https://env-a.yonyoucloud.com", "dev"));
        try {
            YmsConfigSyncService.verifyConfigBundleScope(configDir, "https://env-a.yonyoucloud.com", "dev", true);
            Assert.fail("Expected BusinessException for non-container yonbip_config.json");
        } catch (BusinessException expected) {
            Assert.assertTrue(expected.getMessage().contains("yonbip_config.json"));
        }
    }

    @Test
    public void cleanYmsHomePreservesCustomJsonNonYmsModulesAndCustomLogs() throws Exception {
        Path root = temp.newFolder("yms-home").toPath();
        Files.writeString(root.resolve("yms.jar"), "test", StandardCharsets.UTF_8);
        Path configDir = Files.createDirectories(root.resolve("config"));
        Path customJson = configDir.resolve("my-custom.json");
        Files.writeString(customJson, "{\"keep\":true}", StandardCharsets.UTF_8);
        Path managedJson = configDir.resolve("module_config.json");
        Files.writeString(managedJson, "{}", StandardCharsets.UTF_8);
        Files.writeString(configDir.resolve(".yms_console_config.manifest"), "module_config.json\n", StandardCharsets.UTF_8);

        // Deployed YMS module + user custom directory under modules/
        Path ymsModXml = root.resolve("modules/grp/demo-mod/WEB-INF/classes/iuap-yms-module/module.xml");
        Files.createDirectories(ymsModXml.getParent());
        Files.writeString(ymsModXml, "<module name=\"demo\" context=\"/demo\"/>", StandardCharsets.UTF_8);
        Path customModFile = root.resolve("modules/custom-user-dir/notes.txt");
        Files.createDirectories(customModFile.getParent());
        Files.writeString(customModFile, "user-keep", StandardCharsets.UTF_8);

        // YMS log + user custom log
        Path logsDir = Files.createDirectories(root.resolve("logs"));
        Path ymsLog = logsDir.resolve("yms-app.log");
        Path customLog = logsDir.resolve("my-custom.log");
        Files.writeString(ymsLog, "yms", StandardCharsets.UTF_8);
        Files.writeString(customLog, "custom", StandardCharsets.UTF_8);

        YmsHomeDeployService.cleanYmsHomeDirectory(root, null, null);

        Assert.assertFalse("Plugin-owned yms.jar must be deleted", Files.exists(root.resolve("yms.jar")));
        Assert.assertFalse("Manifest-owned module_config.json must be deleted", Files.exists(managedJson));
        Assert.assertTrue("User custom JSON must be preserved", Files.exists(customJson));
        Assert.assertFalse("YMS deployed module must be deleted", Files.exists(ymsModXml));
        Assert.assertTrue("User custom directory under modules/ must be preserved", Files.exists(customModFile));
        Assert.assertFalse("YMS log must be deleted", Files.exists(ymsLog));
        Assert.assertTrue("User custom log must be preserved", Files.exists(customLog));
    }

    @Test
    public void rejectsCorruptedEmptyArrayOrInvalidFieldIpNodeMappingOnPreLaunch() throws Exception {
        Path root = temp.newFolder("yms-route-validate").toPath();
        Path cfg = Files.createDirectories(root.resolve("config"));
        String host = "https://example.invalid";
        YmsConfigSyncService.writeScopedConsoleConfigs(
                cfg, host, "dev",
                Map.of(
                        "module_config.json", new JsonObject(),
                        "yms_middleware.json", new JsonObject(),
                        "yonbip_config.json", new JsonObject()
                )
        );
        YmsConfigSyncService.writeScopedIpNodeMapping(cfg, host, "dev", new JsonObject());

        // 1. Valid object passes
        YmsRunConfigGenerator.verifyPreLaunchEnvironment(
                root, Map.of("mw_profiles_active", "dev", "YMS_ENABLE_MODULE", "app"), host, "dev");

        // 2. Truncated object "{" -> REJECTED
        Files.writeString(cfg.resolve("ip_node_mapping.json"), "{", StandardCharsets.UTF_8);
        Assert.assertThrows(BusinessException.class, () ->
                YmsRunConfigGenerator.verifyPreLaunchEnvironment(
                        root, Map.of("mw_profiles_active", "dev", "YMS_ENABLE_MODULE", "app"), host, "dev"));

        // 3. Empty file -> REJECTED
        Files.writeString(cfg.resolve("ip_node_mapping.json"), "   ", StandardCharsets.UTF_8);
        Assert.assertThrows(BusinessException.class, () ->
                YmsRunConfigGenerator.verifyPreLaunchEnvironment(
                        root, Map.of("mw_profiles_active", "dev", "YMS_ENABLE_MODULE", "app"), host, "dev"));

        // 4. JSON array "[]" -> REJECTED
        Files.writeString(cfg.resolve("ip_node_mapping.json"), "[]", StandardCharsets.UTF_8);
        Assert.assertThrows(BusinessException.class, () ->
                YmsRunConfigGenerator.verifyPreLaunchEnvironment(
                        root, Map.of("mw_profiles_active", "dev", "YMS_ENABLE_MODULE", "app"), host, "dev"));

        // 5. Invalid ip_nodes field type -> REJECTED
        Files.writeString(cfg.resolve("ip_node_mapping.json"), "{\"app\":{\"context\":\"/app\",\"ip_nodes\":\"not-array\"}}", StandardCharsets.UTF_8);
        Assert.assertThrows(BusinessException.class, () ->
                YmsRunConfigGenerator.verifyPreLaunchEnvironment(
                        root, Map.of("mw_profiles_active", "dev", "YMS_ENABLE_MODULE", "app"), host, "dev"));

        // 6. Valid route object with context & ip_nodes -> PASSES
        Files.writeString(cfg.resolve("ip_node_mapping.json"), "{\"app\":{\"context\":\"/app\",\"ip_nodes\":[\"127.0.0.1:62871\"]}}", StandardCharsets.UTF_8);
        YmsRunConfigGenerator.verifyPreLaunchEnvironment(
                root, Map.of("mw_profiles_active", "dev", "YMS_ENABLE_MODULE", "app"), host, "dev");
    }
}
