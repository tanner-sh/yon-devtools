package com.tanner.bip.yms;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class ChromeCdpProtocolTest {

    @Test
    public void buildsOfficialIsolatedChromeArguments() {
        Path profileDir = Paths.get("/tmp/yon-devtools-chrome-test");
        List<String> args = ChromeCdpLauncher.buildChromeArguments(9225, profileDir, "about:blank");

        assertTrue(args.contains("--remote-debugging-port=9225"));
        assertTrue(args.contains("--user-data-dir=" + profileDir.toAbsolutePath()));
        assertTrue(args.contains("--remote-allow-origins=*"));
        assertTrue(args.contains("--ignore-certificate-errors"));
        assertTrue(args.contains("--disable-web-security"));
        assertEquals("about:blank", args.get(args.size() - 1));
    }

    @Test
    public void buildsSetCookiePayloadForDomainAndIpHostsProperly() {
        String domainCmd = ChromeCdpLauncher.buildSetRdbgaCookiePayload(
                7,
                "https://c2.yonyoucloud.com/workbench",
                "ZGVtbz0x"
        );
        JsonObject domainJson = JsonParser.parseString(domainCmd).getAsJsonObject();
        assertEquals(7, domainJson.get("id").getAsInt());
        assertEquals("Network.setCookie", domainJson.get("method").getAsString());
        JsonObject domainParams = domainJson.getAsJsonObject("params");
        assertEquals("rdbga", domainParams.get("name").getAsString());
        assertEquals("ZGVtbz0x", domainParams.get("value").getAsString());
        assertEquals("https://c2.yonyoucloud.com", domainParams.get("url").getAsString());
        assertEquals("c2.yonyoucloud.com", domainParams.get("domain").getAsString());
        assertEquals("/", domainParams.get("path").getAsString());

        String ipCmd = ChromeCdpLauncher.buildSetRdbgaCookiePayload(
                8,
                "https://172.20.10.15:8443/",
                "aXA9MQ=="
        );
        JsonObject ipParams = JsonParser.parseString(ipCmd).getAsJsonObject().getAsJsonObject("params");
        assertEquals("https://172.20.10.15:8443", ipParams.get("url").getAsString());
        assertFalse("IPv4 literal host must omit domain attribute so Chromium sets host-only cookie",
                ipParams.has("domain"));
    }

    @Test
    public void selectsPreferredWorkbenchPageTargetOverBackgroundWorkers() {
        String targetsJson = """
                [
                  {
                    "id": "sw-1",
                    "type": "service_worker",
                    "url": "https://c2.yonyoucloud.com/sw.js",
                    "webSocketDebuggerUrl": "ws://127.0.0.1:9222/devtools/page/sw-1"
                  },
                  {
                    "id": "blank-1",
                    "type": "page",
                    "url": "about:blank",
                    "webSocketDebuggerUrl": "ws://127.0.0.1:9222/devtools/page/blank-1"
                  },
                  {
                    "id": "wb-1",
                    "type": "page",
                    "url": "https://c2.yonyoucloud.com/iuap-apcom-workbench/",
                    "webSocketDebuggerUrl": "ws://127.0.0.1:9222/devtools/page/wb-1"
                  }
                ]
                """;

        ChromeCdpLauncher.CdpPageTarget selected =
                ChromeCdpLauncher.selectPageTarget(targetsJson, "c2.yonyoucloud.com");
        assertNotNull(selected);
        assertEquals("wb-1", selected.getId());

        ChromeCdpLauncher.CdpPageTarget fallback =
                ChromeCdpLauncher.selectPageTarget(targetsJson, "other.example.com");
        assertNotNull(fallback);
        assertEquals("blank-1", fallback.getId());
    }

    @Test
    public void filtersSessionCookiesByDomainAndIgnoresUnauthenticatedRdbgaOnlyTabs() {
        JsonArray rdbgaOnly = JsonParser.parseString("""
                [
                  {"name": "rdbga", "value": "ZGVtbw==", "domain": "c2.yonyoucloud.com"}
                ]
                """).getAsJsonArray();
        assertNull(ChromeCdpLauncher.filterAndFormatCookiesForOrigin(rdbgaOnly, "https://c2.yonyoucloud.com"));

        JsonArray preLoginCasOnly = JsonParser.parseString("""
                [
                  {"name": "rdbga", "value": "ZGVtbw==", "domain": "10.16.53.50", "path": "/"},
                  {"name": "JSESSIONID", "value": "pre_login_sid", "domain": "10.16.53.50", "path": "/"},
                  {"name": "_yht_code_uuid", "value": "uuid_1", "domain": "10.16.53.50", "path": "/"}
                ]
                """).getAsJsonArray();
        assertNull("Pre-login cookies without yht_access_token must not be treated as authenticated session",
                ChromeCdpLauncher.filterAndFormatCookiesForOrigin(preLoginCasOnly, "http://10.16.53.50"));

        JsonArray loggedIn = JsonParser.parseString("""
                [
                  {"name": "rdbga", "value": "ZGVtbw==", "domain": "c2.yonyoucloud.com", "path": "/"},
                  {"name": "JSESSIONID", "value": "root_sid", "domain": "c2.yonyoucloud.com", "path": "/"},
                  {"name": "JSESSIONID", "value": "cas_sid_should_skip", "domain": "c2.yonyoucloud.com", "path": "/cas"},
                  {"name": "TGC", "value": "tgt_secret", "domain": "c2.yonyoucloud.com", "path": "/cas"},
                  {"name": "yht_access_token", "value": "tok_12345", "domain": ".yonyoucloud.com"},
                  {"name": "foreign_cookie", "value": "nope", "domain": ".otherdomain.com"}
                ]
                """).getAsJsonArray();
        String formatted = ChromeCdpLauncher.filterAndFormatCookiesForOrigin(loggedIn, "https://c2.yonyoucloud.com");
        assertNotNull(formatted);
        assertTrue(formatted.contains("yht_access_token=tok_12345"));
        assertTrue(formatted.contains("rdbga=ZGVtbw=="));
        assertTrue(formatted.contains("JSESSIONID=root_sid"));
        assertFalse(formatted.contains("cas_sid_should_skip"));
        assertFalse(formatted.contains("TGC="));
        assertFalse(formatted.contains("foreign_cookie"));
    }

    @Test
    public void mirrorsWorkbenchSessionCookiesAndRdbgaToLocalDevOrigins() {
        List<String> localOrigins = ChromeCdpLauncher.buildLocalMirrorOrigins("192.0.2.25");
        assertTrue(localOrigins.contains("http://127.0.0.1/"));
        assertTrue(localOrigins.contains("http://localhost/"));
        assertTrue(localOrigins.contains("http://192.0.2.25/"));

        JsonArray browserCookies = JsonParser.parseString("""
                [
                  {"name": "yht_access_token", "value": "tok_abc", "domain": "192.0.2.10", "path": "/", "httpOnly": true},
                  {"name": "tenantid", "value": "t_001", "domain": "192.0.2.10", "path": "/", "httpOnly": false},
                  {"name": "__Host-strict", "value": "sec", "domain": "192.0.2.10", "path": "/", "httpOnly": true},
                  {"name": "unrelated", "value": "skip", "domain": ".example.org", "path": "/", "httpOnly": false}
                ]
                """).getAsJsonArray();

        JsonArray mirrored = ChromeCdpLauncher.buildMirroredCookiesPayload(
                browserCookies,
                "http://192.0.2.10",
                "ZGVtbz0x",
                List.of("http://127.0.0.1/", "http://localhost/", "https://127.0.0.1/")
        );
        assertNotNull(mirrored);

        boolean restoredWorkbenchRdbga = false;
        boolean mirroredTokenTo127 = false;
        boolean mirroredTokenToLocalhost = false;
        boolean leakedHostCookieToHttp = false;
        boolean leakedForeignCookie = false;

        for (int i = 0; i < mirrored.size(); i++) {
            JsonObject c = mirrored.get(i).getAsJsonObject();
            String name = c.get("name").getAsString();
            String url = c.get("url").getAsString();
            if ("rdbga".equals(name) && "http://192.0.2.10".equals(url)) {
                restoredWorkbenchRdbga = true;
                assertFalse("IPv4 literal workbench cookie must omit domain", c.has("domain"));
            }
            if ("yht_access_token".equals(name) && "http://127.0.0.1/".equals(url)) {
                mirroredTokenTo127 = true;
                assertEquals("tok_abc", c.get("value").getAsString());
                assertTrue(c.get("httpOnly").getAsBoolean());
                assertFalse(c.get("secure").getAsBoolean());
            }
            if ("yht_access_token".equals(name) && "http://localhost/".equals(url)) {
                mirroredTokenToLocalhost = true;
            }
            if ("__Host-strict".equals(name) && url.startsWith("http://")) {
                leakedHostCookieToHttp = true;
            }
            if ("unrelated".equals(name)) {
                leakedForeignCookie = true;
            }
        }

        assertTrue("Missing rdbga on workbench (e.g. after browser cache clear) must be restored", restoredWorkbenchRdbga);
        assertTrue(mirroredTokenTo127);
        assertTrue(mirroredTokenToLocalhost);
        assertFalse(leakedHostCookieToHttp);
        assertFalse(leakedForeignCookie);

        // Once all local targets and workbench hold identical cookies, subsequent polls must return null (no-op)
        JsonArray alreadySynced = JsonParser.parseString("""
                [
                  {"name": "yht_access_token", "value": "tok_abc", "domain": "192.0.2.10", "path": "/", "httpOnly": true},
                  {"name": "rdbga", "value": "ZGVtbz0x", "domain": "192.0.2.10", "path": "/", "httpOnly": false},
                  {"name": "yht_access_token", "value": "tok_abc", "domain": "127.0.0.1", "path": "/", "httpOnly": true},
                  {"name": "rdbga", "value": "ZGVtbz0x", "domain": "127.0.0.1", "path": "/", "httpOnly": false},
                  {"name": "yht_access_token", "value": "tok_abc", "domain": "localhost", "path": "/", "httpOnly": true},
                  {"name": "rdbga", "value": "ZGVtbz0x", "domain": "localhost", "path": "/", "httpOnly": false}
                ]
                """).getAsJsonArray();
        assertNull(ChromeCdpLauncher.buildMirroredCookiesPayload(
                alreadySynced,
                "http://192.0.2.10",
                "ZGVtbz0x",
                List.of("http://127.0.0.1/", "http://localhost/")
        ));
    }

    @Test
    public void emptiedLocalRouteNeverMirrorsStaleRdbgaAndDeletesOnlyPluginWrittenRoute() {
        JsonArray all = JsonParser.parseString("""
                [
                  {"name": "rdbga", "value": "old-route", "domain": "wb.invalid", "path": "/"},
                  {"name": "rdbga", "value": "old-route", "domain": "localhost", "path": "/"}
                ]
                """).getAsJsonArray();

        // 1. Even without prior managed record, empty local route MUST NOT mirror stale workbench rdbga to localhost
        ChromeCdpLauncher.CookieSyncPlan planWithoutRecord = ChromeCdpLauncher.computeCookieSyncPlan(
                all, "https://wb.invalid", "", List.of("http://localhost/"), java.util.Set.of()
        );
        assertNull("Stale workbench rdbga must not be mirrored when local route is empty", planWithoutRecord.getCookiesToSet());
        assertTrue("Unknown workbench rdbga should not be deleted without ownership proof", planWithoutRecord.getCookiesToDelete().isEmpty());

        // 2. When plugin previously wrote "old-route" and local route is now cleared -> deletes matching old-route on both workbench and localhost!
        ChromeCdpLauncher.CookieSyncPlan planWithManagedRecord = ChromeCdpLauncher.computeCookieSyncPlan(
                all, "https://wb.invalid", "", List.of("http://localhost/"), java.util.Set.of(), "old-route"
        );
        assertNull(planWithManagedRecord.getCookiesToSet());
        assertEquals(2, planWithManagedRecord.getCookiesToDelete().size());
        assertTrue(planWithManagedRecord.getCookiesToDelete().stream()
                .anyMatch(d -> "rdbga".equals(d.getName()) && "https://wb.invalid".equals(d.getUrl())));
        assertTrue(planWithManagedRecord.getCookiesToDelete().stream()
                .anyMatch(d -> "rdbga".equals(d.getName()) && "http://localhost/".equals(d.getUrl())));

        // 3. When user manually replaced rdbga with "user-custom-route" != lastManagedRdbga -> do NOT delete user's custom route!
        JsonArray userCustom = JsonParser.parseString("""
                [
                  {"name": "rdbga", "value": "user-custom-route", "domain": "wb.invalid", "path": "/"}
                ]
                """).getAsJsonArray();
        ChromeCdpLauncher.CookieSyncPlan planUserCustom = ChromeCdpLauncher.computeCookieSyncPlan(
                userCustom, "https://wb.invalid", "", List.of("http://localhost/"), java.util.Set.of(), "old-route"
        );
        assertNull(planUserCustom.getCookiesToSet());
        assertTrue("User-defined rdbga must not be deleted", planUserCustom.getCookiesToDelete().isEmpty());
    }

    @Test
    public void verifiesDebugInstanceIdentityAndCleansUpStaleOrReusedPortMarkers() throws Exception {
        Path profileA = java.nio.file.Files.createTempDirectory("cdp-profile-a");
        Path profileB = java.nio.file.Files.createTempDirectory("cdp-profile-b");
        try {
            ChromeCdpLauncher.DebugInstanceMarker markerA = new ChromeCdpLauncher.DebugInstanceMarker(
                    9222,
                    12345L,
                    profileA.toAbsolutePath().normalize().toString(),
                    "inst-aaa",
                    "ws://127.0.0.1:9222/devtools/browser/uuid-A"
            );

            // Exact match passes
            assertTrue(ChromeCdpLauncher.verifyDebugInstanceIdentity(
                    markerA,
                    profileA,
                    "ws://127.0.0.1:9222/devtools/browser/uuid-A",
                    pid -> pid == 12345L,
                    pid -> "chrome --user-data-dir=" + profileA.toAbsolutePath().normalize() + " --yon-devtools-instance=inst-aaa"
            ));

            // Another browser grabbed port 9222 -> different browserWsUrl -> REJECTED!
            assertFalse(ChromeCdpLauncher.verifyDebugInstanceIdentity(
                    markerA,
                    profileA,
                    "ws://127.0.0.1:9222/devtools/browser/uuid-B",
                    pid -> pid == 12345L,
                    pid -> "chrome --user-data-dir=" + profileA.toAbsolutePath().normalize() + " --yon-devtools-instance=inst-aaa"
            ));

            // Process exited -> REJECTED!
            assertFalse(ChromeCdpLauncher.verifyDebugInstanceIdentity(
                    markerA,
                    profileA,
                    "ws://127.0.0.1:9222/devtools/browser/uuid-A",
                    pid -> false,
                    pid -> ""
            ));

            // Wrong profile dir -> REJECTED!
            assertFalse(ChromeCdpLauncher.verifyDebugInstanceIdentity(
                    markerA,
                    profileB,
                    "ws://127.0.0.1:9222/devtools/browser/uuid-A",
                    pid -> true,
                    pid -> ""
            ));

            // Wrong instance token in command line -> REJECTED!
            assertFalse(ChromeCdpLauncher.verifyDebugInstanceIdentity(
                    markerA,
                    profileA,
                    "ws://127.0.0.1:9222/devtools/browser/uuid-A",
                    pid -> true,
                    pid -> "chrome --user-data-dir=" + profileA.toAbsolutePath().normalize() + " --yon-devtools-instance=inst-other"
            ));

            // Legacy plain-integer marker file cannot prove identity -> rejected and cleaned up!
            Path markerFile = profileA.resolve(".cdp-port");
            java.nio.file.Files.writeString(markerFile, "9222", java.nio.charset.StandardCharsets.UTF_8);
            assertNull(ChromeCdpLauncher.INSTANCE.findAliveDebugPort$yon_devtools(
                    profileA,
                    port -> "ws://127.0.0.1:9222/devtools/browser/uuid-other",
                    pid -> true,
                    pid -> ""
            ));
            assertFalse("Unverified legacy port marker must be deleted", java.nio.file.Files.exists(markerFile));
        } finally {
            com.intellij.openapi.util.io.FileUtil.delete(profileA.toFile());
            com.intellij.openapi.util.io.FileUtil.delete(profileB.toFile());
        }
    }
}
