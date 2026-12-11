package com.tanner.bip.yms;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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
    }
}
