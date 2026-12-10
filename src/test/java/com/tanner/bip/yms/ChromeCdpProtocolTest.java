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
        Path profileDir = Paths.get("/tmp/uap-dev-chrome-test");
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

        JsonArray loggedIn = JsonParser.parseString("""
                [
                  {"name": "rdbga", "value": "ZGVtbw==", "domain": "c2.yonyoucloud.com"},
                  {"name": "yht_access_token", "value": "tok_12345", "domain": ".yonyoucloud.com"},
                  {"name": "foreign_cookie", "value": "nope", "domain": ".otherdomain.com"}
                ]
                """).getAsJsonArray();
        String formatted = ChromeCdpLauncher.filterAndFormatCookiesForOrigin(loggedIn, "https://c2.yonyoucloud.com");
        assertNotNull(formatted);
        assertTrue(formatted.contains("yht_access_token=tok_12345"));
        assertTrue(formatted.contains("rdbga=ZGVtbw=="));
        assertFalse(formatted.contains("foreign_cookie"));
    }
}
