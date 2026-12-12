package com.tanner.base;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class UapHomeProfileDetectorTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void detectsTomcat85MixedMultiAppHome() throws Exception {
        Path home = tempFolder.newFolder("fbip_v8_home").toPath();
        writeJar(home.resolve("middleware/tcsrc.jar"),
                "org/apache/tomcat/util/file/ConfigFileLoader.class",
                "org/apache/catalina/loader/ParallelWebappClassLoader.class");
        Files.createDirectories(home.resolve("external/lib"));
        writeJar(home.resolve("external/lib/pubplatform_baseLevel-1.jar"), "nccloud/Dummy.class");

        // nccloud (migrated)
        writeText(home.resolve("hotwebs/nccloud/WEB-INF/web.xml"), "<web-app>nccloud.framework</web-app>");
        writeText(home.resolve("hotwebs/nccloud/WEB-INF/extend/yyconfig/modules/a/action/a.xml"), "<actions/>");

        // nccloud1 (unmigrated)
        writeText(home.resolve("hotwebs/nccloud1/WEB-INF/web.xml"), "<web-app>nccloud.framework</web-app>");
        writeJar(home.resolve("hotwebs/nccloud1/WEB-INF/lib/biz.jar"), "nccloud/Biz.class");

        // nccloud2 (mixed: both lib and extend)
        writeText(home.resolve("hotwebs/nccloud2/WEB-INF/web.xml"), "<web-app>nccloud.framework</web-app>");
        writeJar(home.resolve("hotwebs/nccloud2/WEB-INF/lib/biz2.jar"), "nccloud/Biz2.class");
        writeText(home.resolve("hotwebs/nccloud2/WEB-INF/extend/yyconfig/modules/b/action/b.xml"), "<actions/>");

        // non-primary helper app
        writeText(home.resolve("hotwebs/fs/WEB-INF/web.xml"), "<web-app>fs</web-app>");

        UapHomeProfileDetector.UapHomeProfile profile = UapHomeProfileDetector.detect(home);
        assertEquals(UapHomeProfileDetector.ContainerKind.CLASSIC_TOMCAT85, profile.getContainerKind());
        assertTrue(profile.getSupportsZeroMutationHook());
        assertEquals("nccloud", profile.getDefaultActiveWebApp());
        assertEquals(UapHomeProfileDetector.MigrationState.MIGRATED, profile.getMigrationState());
        assertEquals(4, profile.getWebApps().size());
        assertEquals(3, profile.getPrimaryWebApps().size());

        assertNotNull(profile.resolveActiveWebApp("nccloud1"));
        assertEquals("nccloud1", profile.resolveActiveWebAppName("nccloud1"));
        assertEquals(
                home.resolve("hotwebs/nccloud1/WEB-INF/lib").toAbsolutePath().normalize(),
                profile.resolveWebInfLibDir("nccloud1")
        );
    }

    @Test
    public void detectsTomcat9FbipHomeAndDefaultFbipApp() throws Exception {
        Path home = tempFolder.newFolder("fbip_v81_home").toPath();
        writeJar(home.resolve("middleware/tc-tomcat-embed-core.jar"),
                "org/apache/tomcat/util/file/ConfigFileLoader.class",
                "org/apache/catalina/loader/ParallelWebappClassLoader.class");
        writeText(home.resolve("hotwebs/fbip/WEB-INF/web.xml"), "<web-app>nccloud.framework</web-app>");
        writeJar(home.resolve("hotwebs/fbip/WEB-INF/lib/pub.jar"), "nccloud/Pub.class");

        UapHomeProfileDetector.UapHomeProfile profile = UapHomeProfileDetector.detect(home);
        assertEquals(UapHomeProfileDetector.ContainerKind.CLASSIC_TOMCAT9, profile.getContainerKind());
        assertTrue(profile.getSupportsZeroMutationHook());
        assertEquals("fbip", profile.getDefaultActiveWebApp());
        assertEquals(UapHomeProfileDetector.MigrationState.UNMIGRATED, profile.getMigrationState());
        assertEquals(
                home.resolve("hotwebs/fbip/WEB-INF/extend").toAbsolutePath().normalize(),
                profile.resolveExtendDir(null)
        );
    }

    @Test
    public void detectsLegacyTomcat7Nc65Home() throws Exception {
        Path home = tempFolder.newFolder("nc65_home").toPath();
        writeJar(home.resolve("middleware/tomcat.jar"), "org/apache/catalina/loader/WebappClassLoader.class");
        writeJar(home.resolve("middleware/mw.jar"), "ufmiddle/start/tomcat/StartDirectServer.class");
        writeText(home.resolve("hotwebs/uapim/WEB-INF/web.xml"), "<web-app/>");

        UapHomeProfileDetector.UapHomeProfile profile = UapHomeProfileDetector.detect(home);
        assertEquals(UapHomeProfileDetector.ContainerKind.CLASSIC_TOMCAT7, profile.getContainerKind());
        assertFalse(profile.getSupportsZeroMutationHook());
        assertEquals(UapHomeProfileDetector.MigrationState.NOT_APPLICABLE, profile.getMigrationState());
        assertEquals("", profile.getDefaultActiveWebApp());
    }

    @Test
    public void detectsFbip82SpringBootBothOuterAndInnerRoot() throws Exception {
        Path outer = tempFolder.newFolder("fbip_v82_home").toPath();
        Path inner = outer.resolve("fbip");
        writeText(inner.resolve("WEB-INF/classes/nccloud/FBIPApplication.class"), "bytecode");
        writeJar(inner.resolve("WEB-INF/lib/app.jar"), "nccloud/App.class");

        UapHomeProfileDetector.UapHomeProfile outerProfile = UapHomeProfileDetector.detect(outer);
        assertEquals(UapHomeProfileDetector.ContainerKind.FBIP_SPRING_BOOT, outerProfile.getContainerKind());
        assertTrue(outerProfile.isSpringBootLayout());
        assertFalse(outerProfile.getSupportsZeroMutationHook());
        assertEquals(inner.toAbsolutePath().normalize(), outerProfile.getEffectiveAppRoot());
        assertEquals(inner.resolve("WEB-INF/extend").toAbsolutePath().normalize(), outerProfile.resolveExtendDir(null));

        UapHomeProfileDetector.UapHomeProfile innerProfile = UapHomeProfileDetector.detect(inner);
        assertEquals(UapHomeProfileDetector.ContainerKind.FBIP_SPRING_BOOT, innerProfile.getContainerKind());
        assertEquals(inner.toAbsolutePath().normalize(), innerProfile.getEffectiveAppRoot());
    }

    private static void writeText(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        Files.write(path, content.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeJar(Path jarPath, String... entryNames) throws IOException {
        Files.createDirectories(jarPath.getParent());
        try (OutputStream fos = Files.newOutputStream(jarPath);
             JarOutputStream jos = new JarOutputStream(fos)) {
            for (String entryName : entryNames) {
                jos.putNextEntry(new JarEntry(entryName));
                jos.write(new byte[]{1, 2, 3});
                jos.closeEntry();
            }
        }
    }
}
