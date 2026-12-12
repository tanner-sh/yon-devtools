package com.tanner.extend.action;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ExtendCopyUtilDynamicAppTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void copiesIntoDetectedFbipAppAndExplicitSelectedAppAndFbip82Layout() throws Exception {
        Path source = tempFolder.newFolder("project").toPath()
                .resolve("src/client/yyconfig/modules/demo/action/demo.xml");
        Files.createDirectories(source.getParent());
        Files.write(source, "<actions/>".getBytes(StandardCharsets.UTF_8));

        // 1. fbip_v81-style Home (only hotwebs/fbip)
        Path fbipV81 = tempFolder.newFolder("fbip_v81_home").toPath();
        Files.createDirectories(fbipV81.resolve("middleware"));
        Path fbipWebXml = fbipV81.resolve("hotwebs/fbip/WEB-INF/web.xml");
        Files.createDirectories(fbipWebXml.getParent());
        Files.write(fbipWebXml, "<web-app>nccloud.framework</web-app>".getBytes(StandardCharsets.UTF_8));

        int copied1 = ExtendCopyUtil.copyToNCHome(fbipV81.toString(), source, null, null);
        assertEquals(1, copied1);
        assertTrue(Files.isRegularFile(
                fbipV81.resolve("hotwebs/fbip/WEB-INF/extend/yyconfig/modules/demo/action/demo.xml")
        ));

        // 2. Multi-app Home with explicit activeWebApp = "nccloud1"
        Path multiApp = tempFolder.newFolder("fbip_v8_home").toPath();
        Files.createDirectories(multiApp.resolve("middleware"));
        for (String app : new String[]{"nccloud", "nccloud1"}) {
            Path wx = multiApp.resolve("hotwebs/" + app + "/WEB-INF/web.xml");
            Files.createDirectories(wx.getParent());
            Files.write(wx, "<web-app>nccloud.framework</web-app>".getBytes(StandardCharsets.UTF_8));
        }

        int copied2 = ExtendCopyUtil.copyToNCHome(multiApp.toString(), source, "nccloud1", null);
        assertEquals(1, copied2);
        assertTrue(Files.isRegularFile(
                multiApp.resolve("hotwebs/nccloud1/WEB-INF/extend/yyconfig/modules/demo/action/demo.xml")
        ));

        // 3. fbip_v82 Spring Boot flat layout
        Path v82 = tempFolder.newFolder("fbip_v82_home").toPath();
        Path bootClass = v82.resolve("fbip/WEB-INF/classes/nccloud/FBIPApplication.class");
        Files.createDirectories(bootClass.getParent());
        Files.write(bootClass, new byte[]{1});

        int copied3 = ExtendCopyUtil.copyToNCHome(v82.toString(), source, null, null);
        assertEquals(1, copied3);
        assertTrue(Files.isRegularFile(
                v82.resolve("fbip/WEB-INF/extend/yyconfig/modules/demo/action/demo.xml")
        ));
    }
}
