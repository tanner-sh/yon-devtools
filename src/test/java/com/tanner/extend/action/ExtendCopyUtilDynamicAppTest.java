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

    @Test
    public void rejectsMissingExplicitWebAppInsteadOfOverwritingAnotherApp() throws Exception {
        Path home = tempFolder.newFolder("strict-app-home").toPath();
        Path src = tempFolder.newFolder("strict-app-src").toPath();
        Path nccloudWebXml = home.resolve("hotwebs/nccloud/WEB-INF/web.xml");
        Files.createDirectories(nccloudWebXml.getParent());
        Files.writeString(nccloudWebXml, "<web-app/>", StandardCharsets.UTF_8);

        Path existingNccloudAction = home.resolve("hotwebs/nccloud/WEB-INF/extend/yyconfig/modules/m/action/action.xml");
        Files.createDirectories(existingNccloudAction.getParent());
        Files.writeString(existingNccloudAction, "<actions name='existing-nccloud'/>", StandardCharsets.UTF_8);

        Path srcFile = src.resolve("yyconfig/modules/m/action/action.xml");
        Files.createDirectories(srcFile.getParent());
        Files.writeString(srcFile, "<actions name='for-nccloud1'/>", StandardCharsets.UTF_8);

        try {
            ExtendCopyUtil.copyToNCHome(home.toString(), srcFile, "nccloud1", null);
            org.junit.Assert.fail("Expected BusinessException when explicit target app nccloud1 is missing");
        } catch (com.tanner.base.BusinessException expected) {
            assertTrue(expected.getMessage().contains("nccloud1"));
            assertTrue(expected.getMessage().contains("nccloud"));
        }

        // nccloud's existing file must remain untouched, and nccloud1 must not be created
        assertEquals("<actions name='existing-nccloud'/>", Files.readString(existingNccloudAction, StandardCharsets.UTF_8));
        org.junit.Assert.assertFalse(Files.exists(home.resolve("hotwebs/nccloud1")));
    }

    @Test
    public void rejectsDifferingSameTargetCollisionsAndDeduplicatesIdenticalContent() throws Exception {
        Path home = tempFolder.newFolder("batch-conflict-home").toPath();
        Path srcConflict = tempFolder.newFolder("batch-conflict-src").toPath();
        String rel = "yyconfig/modules/m/action/test.xml";
        Path a = srcConflict.resolve("a/src/client/" + rel);
        Path b = srcConflict.resolve("b/src/client/" + rel);
        Files.createDirectories(a.getParent());
        Files.createDirectories(b.getParent());
        Files.writeString(a, "<actions name='a'/>", StandardCharsets.UTF_8);
        Files.writeString(b, "<actions name='b'/>", StandardCharsets.UTF_8);

        try {
            ExtendCopyUtil.copyToNCHome(home.toString(), srcConflict, null, null);
            org.junit.Assert.fail("Expected BusinessException on differing-content target collision");
        } catch (com.tanner.base.BusinessException expected) {
            assertTrue(expected.getMessage().contains("冲突"));
            assertTrue(expected.getMessage().contains("a/src/client"));
            assertTrue(expected.getMessage().contains("b/src/client"));
        }
        try (var walk = Files.walk(home)) {
            assertEquals("No files should be written before conflict check passes", 0L, walk.filter(Files::isRegularFile).count());
        }

        // Identical content in two components -> deduplicated and counted once
        Files.writeString(b, "<actions name='a'/>", StandardCharsets.UTF_8);
        int count = ExtendCopyUtil.copyToNCHome(home.toString(), srcConflict, null, null);
        assertEquals(1, count);
        try (var walk = Files.walk(home)) {
            assertEquals(1L, walk.filter(Files::isRegularFile).count());
        }
    }
}
