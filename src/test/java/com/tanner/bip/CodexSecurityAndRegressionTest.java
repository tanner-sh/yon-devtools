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
        List<LangInfo> matches1 = SearchAction.scanLanguageJars(ncHome.toString(), "保存单据", null, warnings);
        assertEquals(1, matches1.size());
        assertEquals("简体中文", matches1.get(0).getLanguage());

        // Second query hits in-memory decoded lines cache
        List<LangInfo> matches2 = SearchAction.scanLanguageJars(ncHome.toString(), "取消", null, warnings);
        assertEquals(1, matches2.size());
        assertEquals(2, matches2.get(0).getLineNumber());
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
