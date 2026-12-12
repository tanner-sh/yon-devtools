package com.tanner.bip;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.tanner.actionsearch.MyChooseByNameItemProvider;
import com.tanner.actionsearch.NccActionItem;
import com.tanner.base.BusinessException;
import com.tanner.bip.yms.ChromeCdpLauncher;
import com.tanner.bip.yms.YmsConfigSyncService;
import com.tanner.bip.yms.YmsHomeDeployService;
import com.tanner.bip.ypr.YprArtifactCollector;
import com.tanner.langsearch.LangInfo;
import com.tanner.langsearch.SearchAction;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class CodexSecurityAndRegressionTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void cleanYmsHomeRejectsAncestorsSymlinksAndSourceRepositories() throws Exception {
        Path outer = tempFolder.newFolder("outer").toPath();
        Path projectRoot = Files.createDirectories(outer.resolve("my-bip-project"));
        Path sourceMarker = Files.writeString(projectRoot.resolve("important.txt"), "keep", StandardCharsets.UTF_8);
        Path fakeUserHome = tempFolder.newFolder("fake-user-home").toPath();

        // 1. Rejects parent/ancestor of projectRoot
        try {
            YmsHomeDeployService.cleanYmsHomeDirectory(outer, projectRoot, fakeUserHome);
            fail("Expected cleanYmsHomeDirectory to reject ancestor of projectRoot");
        } catch (BusinessException expected) {
            assertTrue(Files.exists(sourceMarker));
        }

        // 2. Rejects symlink pointing to projectRoot
        Path symlinkToProject = outer.resolve("yms-home");
        Files.createSymbolicLink(symlinkToProject, projectRoot);
        try {
            YmsHomeDeployService.cleanYmsHomeDirectory(symlinkToProject, projectRoot, fakeUserHome);
            fail("Expected cleanYmsHomeDirectory to reject symlink to projectRoot");
        } catch (BusinessException expected) {
            assertTrue(Files.exists(sourceMarker));
        }
        Files.deleteIfExists(symlinkToProject);

        // 3. Rejects arbitrary directory containing source repo markers (.git / pom.xml)
        Path repoDir = Files.createDirectories(outer.resolve("other-repo"));
        Files.writeString(repoDir.resolve("pom.xml"), "<project/>", StandardCharsets.UTF_8);
        try {
            YmsHomeDeployService.cleanYmsHomeDirectory(repoDir, projectRoot, fakeUserHome);
            fail("Expected cleanYmsHomeDirectory to reject Maven/Git source directory");
        } catch (BusinessException expected) {
            assertTrue(Files.exists(repoDir.resolve("pom.xml")));
        }

        // 4. Allows cleaning a genuine yms-home deployment directory
        Path validYmsHome = Files.createDirectories(projectRoot.resolve("yms-home"));
        Files.createDirectories(validYmsHome.resolve("modules/demo"));
        Files.writeString(validYmsHome.resolve(".libraryProjects.list"), "demo.jar", StandardCharsets.UTF_8);
        YmsHomeDeployService.cleanYmsHomeDirectory(validYmsHome, projectRoot, fakeUserHome);
        assertFalse(Files.exists(validYmsHome.resolve(".libraryProjects.list")));
        assertTrue(Files.exists(sourceMarker));
    }

    @Test
    public void configSyncRejectsPathTraversalFileNames() throws Exception {
        Path configDir = tempFolder.newFolder("yms-config").toPath();

        // parseConsoleConfigResponse rejects tampered responses containing traversal .json keys
        String maliciousJson = """
                {
                  "../escaped.json": {"evil": true},
                  "application.json": {"ok": true}
                }
                """;
        try {
            YmsConfigSyncService.parseConsoleConfigResponse(maliciousJson);
            fail("Expected parseConsoleConfigResponse to reject traversal key ../escaped.json");
        } catch (BusinessException expected) {
            // expected
        }

        String validJson = """
                {
                  "application.json": {"ok": true}
                }
                """;
        Map<String, JsonElement> parsed = YmsConfigSyncService.parseConsoleConfigResponse(validJson);
        assertEquals(1, parsed.size());
        assertTrue(parsed.containsKey("application.json"));

        // resolveSafeConfigFile blocks traversal directly
        for (String unsafe : List.of("../escaped.json", "..\\escaped.json", "/etc/passwd.json", "a/b.json")) {
            try {
                YmsConfigSyncService.resolveSafeConfigFile(configDir, unsafe);
                fail("Expected traversal file name to be rejected: " + unsafe);
            } catch (BusinessException expected) {
                // expected
            }
        }
        Path safe = YmsConfigSyncService.resolveSafeConfigFile(configDir, "application-dev.json");
        assertEquals(configDir.toAbsolutePath().normalize().resolve("application-dev.json"), safe);
    }

    @Test
    public void revokesLocalMirroredSessionCookiesWhenWorkbenchCookieDisappearsOnLogout() {
        List<String> localOrigins = List.of("http://127.0.0.1/", "http://localhost/");

        // Step 1: Logged in on workbench with yht_access_token
        JsonArray loggedInCookies = new JsonArray();
        loggedInCookies.add(cookieObj("yht_access_token", "tok-123", ".yonyoucloud.com", "/"));

        ChromeCdpLauncher.CookieSyncPlan plan1 = ChromeCdpLauncher.computeCookieSyncPlan(
                loggedInCookies,
                "https://bip.yonyoucloud.com",
                "cmRiZ2E=",
                localOrigins,
                java.util.Set.of()
        );
        assertTrue(plan1.getActiveMirroredKeys().contains(new kotlin.Pair<>("yht_access_token", "/")));
        assertTrue(plan1.getCookiesToDelete().isEmpty());

        // Step 2: Workbench logs out (yht_access_token gone from workbench, still lingering on 127.0.0.1 & localhost)
        JsonArray afterLogoutCookies = new JsonArray();
        afterLogoutCookies.add(cookieObj("yht_access_token", "tok-123", "127.0.0.1", "/"));
        afterLogoutCookies.add(cookieObj("yht_access_token", "tok-123", "localhost", "/"));
        afterLogoutCookies.add(cookieObj("rdbga", "cmRiZ2E=", "bip.yonyoucloud.com", "/"));

        ChromeCdpLauncher.CookieSyncPlan plan2 = ChromeCdpLauncher.computeCookieSyncPlan(
                afterLogoutCookies,
                "https://bip.yonyoucloud.com",
                "cmRiZ2E=",
                localOrigins,
                plan1.getActiveMirroredKeys()
        );
        assertEquals(2, plan2.getCookiesToDelete().size());
        assertTrue(plan2.getCookiesToDelete().stream()
                .allMatch(d -> "yht_access_token".equals(d.getName()) && "/".equals(d.getPath())));
    }

    @Test
    public void stagesBothWorkspaceScriptsAndRootSqlWhenBothDirectoriesCoexist() throws Exception {
        Path workspace = tempFolder.newFolder("bip-ws").toPath();
        Path scriptsDir = Files.createDirectories(workspace.resolve("scripts/db/YonBuilder"));
        Files.writeString(scriptsDir.resolve("01-meta.xml"), "<meta/>", StandardCharsets.UTF_8);

        Path sqlDir = Files.createDirectories(workspace.resolve("sql/ddl"));
        Files.writeString(sqlDir.resolve("02-init.sql"), "CREATE TABLE t(id INT);", StandardCharsets.UTF_8);

        Path discDir = Files.createDirectories(workspace.resolve("disks/demo-disc"));
        YprArtifactCollector.stageWorkspaceAndExternalScripts(
                workspace,
                discDir,
                workspace.resolve("scripts")
        );

        assertTrue(Files.isRegularFile(discDir.resolve("scripts/db/YonBuilder/01-meta.xml")));
        assertTrue(Files.isRegularFile(discDir.resolve("scripts/db/ddl/02-init.sql")));
    }

    @Test
    public void cachesAndInvalidatesActionSearchAndLanguageJarEntriesOnModification() throws Exception {
        Path ncHome = tempFolder.newFolder("nchome").toPath();

        // 1. Action XML timestamp cache
        Path actionDir = Files.createDirectories(
                ncHome.resolve("hotwebs/nccloud/WEB-INF/extend/yyconfig/modules/demo/action")
        );
        Path actionXml = actionDir.resolve("demo_action.xml");
        Files.writeString(
                actionXml,
                "<actions><action><name>demo.query</name><label>查询</label><clazz>nccloud.web.DemoQueryAction</clazz></action></actions>",
                StandardCharsets.UTF_8
        );
        List<NccActionItem> firstLoad = MyChooseByNameItemProvider.loadAllNccActionItemsFromHome(ncHome.toString(), null);
        assertEquals(1, firstLoad.size());

        // Modify file with an additional action and bumped mtime
        Files.writeString(
                actionXml,
                "<actions>"
                        + "<action><name>demo.query</name><label>查询</label><clazz>nccloud.web.DemoQueryAction</clazz></action>"
                        + "<action><name>demo.save</name><label>保存</label><clazz>nccloud.web.DemoSaveAction</clazz></action>"
                        + "</actions>",
                StandardCharsets.UTF_8
        );
        List<NccActionItem> secondLoad = MyChooseByNameItemProvider.loadAllNccActionItemsFromHome(ncHome.toString(), null);
        assertEquals(2, secondLoad.size());

        // 2. Language JAR cache
        Path langLib = Files.createDirectories(ncHome.resolve("langlib/simpchn"));
        Path jarPath = langLib.resolve("demo_lang.jar");
        writeLangJar(jarPath, "lang/simpchn/demo.properties", "btn.save=保存单据\nbtn.cancel=取消\n");

        List<String> warnings = new ArrayList<>();
        var index = new SearchAction.Index();
        List<LangInfo> matches1 = index.scanLanguageJars(ncHome.toString(), "保存单据", null, warnings);
        assertEquals(1, matches1.size());
        assertEquals("简体中文", matches1.get(0).getLanguage());

        // Second query hits in-memory decoded lines cache
        List<LangInfo> matches2 = index.scanLanguageJars(ncHome.toString(), "取消", null, warnings);
        assertEquals(1, matches2.size());
        assertEquals(2, matches2.get(0).getLineNumber());
    }

    @Test
    public void blocksCrossOriginAuthRedirectsResignsSameOriginRedirectsAndScopesCookieOrigins() throws Exception {
        // 1. Cookie origin matching prevents reusing old workbench cookies on a newly switched workbench URL
        assertTrue(com.tanner.bip.config.BipCredentialStore.matchesSavedOrigin(
                "https://env-a.yonyoucloud.com",
                "https://env-a.yonyoucloud.com/workbench/"
        ));
        assertFalse(com.tanner.bip.config.BipCredentialStore.matchesSavedOrigin(
                "https://env-a.yonyoucloud.com",
                "https://env-b.yonyoucloud.com"
        ));
        assertFalse(com.tanner.bip.config.BipCredentialStore.matchesSavedOrigin(
                "cookie",
                "https://env-b.yonyoucloud.com"
        ));
        try {
            com.tanner.bip.client.BipHttpClient.requireCookieTargetMatchesOrigin(
                    java.net.URI.create("https://evil.example.com/api"),
                    "https://env-a.yonyoucloud.com"
            );
            fail("Mismatched cookie request target must be rejected");
        } catch (BusinessException expected) {
            // expected
        }

        // 2. Spin up two local HTTP servers on distinct ports (distinct origins) to test YYCToken redirect handling
        java.util.concurrent.atomic.AtomicReference<String> serverBTokens = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> sameOriginHop2Token = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> sameOriginHop1Token = new java.util.concurrent.atomic.AtomicReference<>();

        com.sun.net.httpserver.HttpServer serverB = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        serverB.createContext("/land", exchange -> {
            serverBTokens.set(exchange.getRequestHeaders().getFirst("YYCToken"));
            byte[] ok = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
            exchange.close();
        });
        serverB.start();

        com.sun.net.httpserver.HttpServer serverA = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        int portB = serverB.getAddress().getPort();
        int portA = serverA.getAddress().getPort();

        serverA.createContext("/cross-redirect", exchange -> {
            exchange.getResponseHeaders().set("Location", "http://127.0.0.1:" + portB + "/land");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        serverA.createContext("/same-hop1", exchange -> {
            sameOriginHop1Token.set(exchange.getRequestHeaders().getFirst("YYCToken"));
            exchange.getResponseHeaders().set("Location", "http://127.0.0.1:" + portA + "/same-hop2?step=2");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        serverA.createContext("/same-hop2", exchange -> {
            sameOriginHop2Token.set(exchange.getRequestHeaders().getFirst("YYCToken"));
            byte[] body = "{\"code\":200}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        serverA.start();

        try {
            // Cross-origin redirect MUST be blocked before contacting serverB with YYCToken
            try {
                com.tanner.bip.client.BipHttpClient.getWithAkSk(
                        "http://127.0.0.1:" + portA + "/cross-redirect",
                        "ak-test",
                        "sk-test",
                        Map.of()
                );
                fail("Cross-origin redirect with YYCToken must throw BusinessException");
            } catch (BusinessException expected) {
                assertEquals(null, serverBTokens.get());
            }

            // Same-origin redirect MUST succeed and re-sign YYCToken for the redirected URI query
            String body = com.tanner.bip.client.BipHttpClient.getWithAkSk(
                    "http://127.0.0.1:" + portA + "/same-hop1?step=1",
                    "ak-test",
                    "sk-test",
                    Map.of()
            );
            assertEquals("{\"code\":200}", body);
            org.junit.Assert.assertNotNull(sameOriginHop1Token.get());
            org.junit.Assert.assertNotNull(sameOriginHop2Token.get());
            org.junit.Assert.assertNotEquals(
                    "Same-origin redirect to a different query string must re-sign YYCToken",
                    sameOriginHop1Token.get(),
                    sameOriginHop2Token.get()
            );
        } finally {
            serverA.stop(0);
            serverB.stop(0);
        }
    }

    @Test
    public void refusesCleaningOrdinaryConfigDirectoryAndScopesYmsHomeDeletionToRuntimeArtifacts() throws Exception {
        Path projectRoot = tempFolder.newFolder("proj-root").toPath();

        // 1. Ordinary directory containing only a generic `config/` subdirectory MUST be rejected!
        Path ordinaryDir = tempFolder.newFolder("ordinary-user-folder").toPath();
        Files.writeString(Files.createDirectories(ordinaryDir.resolve("config")).resolve("app.yml"), "port: 8080", StandardCharsets.UTF_8);
        Path preciousDoc = Files.writeString(ordinaryDir.resolve("important-notes.md"), "do-not-delete", StandardCharsets.UTF_8);
        try {
            YmsHomeDeployService.INSTANCE.cleanYmsHomeDirectory(ordinaryDir, projectRoot, tempFolder.getRoot().toPath().getParent());
            fail("Ordinary directory with generic config/ must not pass YMS Home check");
        } catch (BusinessException expected) {
            assertTrue(Files.isRegularFile(preciousDoc));
            assertTrue(Files.isRegularFile(ordinaryDir.resolve("config/app.yml")));
        }

        // 2. Valid YMS Home (identified by yms.jar + config/yonbip_config.json) cleans YMS runtime entries ONLY,
        //    leaving any unrelated user file untouched!
        Path validYmsHome = tempFolder.newFolder("custom-yms-runtime").toPath();
        Files.writeString(validYmsHome.resolve("yms.jar"), "bootstrap", StandardCharsets.UTF_8);
        Files.writeString(Files.createDirectories(validYmsHome.resolve("config")).resolve("yonbip_config.json"), "{}", StandardCharsets.UTF_8);
        Files.writeString(
                Files.createDirectories(validYmsHome.resolve("modules/demo/1.0/WEB-INF/classes/iuap-yms-module")).resolve("module.xml"),
                "<module name=\"demo\" context=\"/demo\"/>",
                StandardCharsets.UTF_8
        );
        Files.writeString(Files.createDirectories(validYmsHome.resolve("workarea")).resolve("tmp.dat"), "tmp", StandardCharsets.UTF_8);
        Path unrelatedUserFile = Files.writeString(validYmsHome.resolve("my-local-readme.txt"), "keep-safe", StandardCharsets.UTF_8);

        YmsHomeDeployService.INSTANCE.cleanYmsHomeDirectory(validYmsHome, projectRoot, tempFolder.getRoot().toPath().getParent());

        assertFalse(Files.exists(validYmsHome.resolve("yms.jar")));
        assertFalse(Files.exists(validYmsHome.resolve("config")));
        assertFalse(Files.exists(validYmsHome.resolve("modules")));
        assertFalse(Files.exists(validYmsHome.resolve("workarea")));
        assertTrue("Unrelated non-YMS file must survive scoped YMS cleanup", Files.isRegularFile(unrelatedUserFile));

        // 3. Other deployment directory having generic `config/module_config.json`, `bin/`, and `lib/` MUST be rejected!
        Path genericDeployDir = tempFolder.newFolder("generic-java-service").toPath();
        Files.writeString(Files.createDirectories(genericDeployDir.resolve("config")).resolve("module_config.json"), "{}", StandardCharsets.UTF_8);
        Path binScript = Files.writeString(Files.createDirectories(genericDeployDir.resolve("bin")).resolve("start.sh"), "#!/bin/sh", StandardCharsets.UTF_8);
        Path libJar = Files.writeString(Files.createDirectories(genericDeployDir.resolve("lib")).resolve("service.jar"), "jar", StandardCharsets.UTF_8);
        try {
            YmsHomeDeployService.INSTANCE.cleanYmsHomeDirectory(genericDeployDir, projectRoot, tempFolder.getRoot().toPath().getParent());
            fail("Generic deployment directory with only config/module_config.json must not pass YMS Home check");
        } catch (BusinessException expected) {
            assertTrue("bin/start.sh must survive!", Files.isRegularFile(binScript));
            assertTrue("lib/service.jar must survive!", Files.isRegularFile(libJar));
        }

        // 4. Even inside a confirmed YMS Home, non-YMS folders like `bin/`, `lib/`, and non-YMS `config/custom.yml` are preserved!
        Path mixedYmsDir = tempFolder.newFolder("mixed-yms-dir").toPath();
        Files.writeString(mixedYmsDir.resolve("yms.jar"), "bootstrap", StandardCharsets.UTF_8);
        Files.writeString(Files.createDirectories(mixedYmsDir.resolve("config")).resolve("yonbip_config.json"), "{}", StandardCharsets.UTF_8);
        Path customYml = Files.writeString(mixedYmsDir.resolve("config/custom-app.yml"), "env: local", StandardCharsets.UTF_8);
        Path customBin = Files.writeString(Files.createDirectories(mixedYmsDir.resolve("bin")).resolve("helper.sh"), "echo ok", StandardCharsets.UTF_8);
        YmsHomeDeployService.INSTANCE.cleanYmsHomeDirectory(mixedYmsDir, projectRoot, tempFolder.getRoot().toPath().getParent());
        assertFalse(Files.exists(mixedYmsDir.resolve("yms.jar")));
        assertFalse(Files.exists(mixedYmsDir.resolve("config/yonbip_config.json")));
        assertTrue("Non-YMS config/custom-app.yml must survive", Files.isRegularFile(customYml));
        assertTrue("bin/helper.sh must never be deleted by YMS cleanup", Files.isRegularFile(customBin));

        // 5. Intermediate symlink ancestor (`external -> sharedExternal`, `modules -> sharedModules`) MUST NEVER
        //    be traversed to delete external `lib/` or external module directories!
        Path sharedExternal = tempFolder.newFolder("shared-outside-external").toPath();
        Path sharedJar = Files.writeString(
                Files.createDirectories(sharedExternal.resolve("lib")).resolve("precious-shared.jar"),
                "shared-bytes",
                StandardCharsets.UTF_8
        );
        Path sharedModules = tempFolder.newFolder("shared-outside-modules").toPath();
        Path sharedModXml = Files.writeString(
                Files.createDirectories(sharedModules.resolve("mod-a/1.0/WEB-INF/classes/iuap-yms-module")).resolve("module.xml"),
                "<module name=\"mod-a\" context=\"/a\"/>",
                StandardCharsets.UTF_8
        );
        Path symlinkedYmsHome = tempFolder.newFolder("yms-with-symlink-ancestors").toPath();
        Files.writeString(symlinkedYmsHome.resolve("yms.jar"), "bootstrap", StandardCharsets.UTF_8);
        try {
            Files.createSymbolicLink(symlinkedYmsHome.resolve("external"), sharedExternal);
            Files.createSymbolicLink(symlinkedYmsHome.resolve("modules"), sharedModules);
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException symlinkUnsupported) {
            return;
        }
        YmsHomeDeployService.INSTANCE.cleanYmsHomeDirectory(symlinkedYmsHome, projectRoot, tempFolder.getRoot().toPath().getParent());
        assertFalse(Files.exists(symlinkedYmsHome.resolve("yms.jar")));
        assertTrue("External shared lib/precious-shared.jar behind symlinked `external` parent must survive!",
                Files.isRegularFile(sharedJar));
        assertTrue("External shared module behind symlinked `modules` parent must survive!",
                Files.isRegularFile(sharedModXml));

        // 6. Directory named `yms-home` containing ONLY `external/lib` (no strong YMS markers) MUST be rejected!
        Path externalLibOnlyYmsHome = Files.createDirectories(tempFolder.newFolder("yms-extlib-only-parent").toPath().resolve("yms-home"));
        Path manualJar = Files.writeString(
                Files.createDirectories(externalLibOnlyYmsHome.resolve("external/lib")).resolve("manual-driver.jar"),
                "manual-jar",
                StandardCharsets.UTF_8
        );
        try {
            YmsHomeDeployService.INSTANCE.cleanYmsHomeDirectory(externalLibOnlyYmsHome, projectRoot, tempFolder.getRoot().toPath().getParent());
            fail("Directory named yms-home with only external/lib must not pass YMS cleanup check");
        } catch (BusinessException expected) {
            assertTrue("Manually maintained external/lib/manual-driver.jar must survive!", Files.isRegularFile(manualJar));
        }
    }

    private static void writeLangJar(Path jarFile, String entryName, String content) throws Exception {
        try (OutputStream fos = Files.newOutputStream(jarFile);
             JarOutputStream jos = new JarOutputStream(fos)) {
            jos.putNextEntry(new JarEntry(entryName));
            jos.write(content.getBytes(StandardCharsets.UTF_16BE));
            jos.closeEntry();
        }
    }

    private static JsonObject cookieObj(String name, String value, String domain, String path) {
        JsonObject obj = new JsonObject();
        obj.addProperty("name", name);
        obj.addProperty("value", value);
        obj.addProperty("domain", domain);
        obj.addProperty("path", path);
        return obj;
    }
}
