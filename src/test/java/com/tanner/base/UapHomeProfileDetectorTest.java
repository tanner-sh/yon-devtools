package com.tanner.base;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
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

    @Test
    public void detectsClassesOnlyWebAppAsPrimaryCandidateR5() throws Exception {
        Path home = tempFolder.newFolder("classes-only-home").toPath();
        writeJar(home.resolve("middleware/tcsrc.jar"),
                "org/apache/tomcat/util/file/ConfigFileLoader.class",
                "org/apache/catalina/loader/ParallelWebappClassLoader.class");
        Files.createDirectories(home.resolve("hotwebs/nccloud/WEB-INF/classes/demo"));
        Files.write(home.resolve("hotwebs/nccloud/WEB-INF/classes/demo/Patch.class"), new byte[]{1, 2, 3});

        UapHomeProfileDetector.UapHomeProfile profile = UapHomeProfileDetector.detect(home);
        assertEquals("nccloud", profile.getDefaultActiveWebApp());
        assertEquals(1, profile.getPrimaryWebApps().size());
        assertFalse(profile.getPrimaryWebApps().get(0).getHasWebXml());
        assertTrue(profile.getPrimaryWebApps().get(0).getClassesFileCount() > 0);
    }

    @Test
    public void parsesResourceInitorTargetAppWithClassPrecedenceR2() throws Exception {
        Path home = tempFolder.newFolder("initor-home").toPath();
        writeJar(home.resolve("middleware/tcsrc.jar"),
                "org/apache/tomcat/util/file/ConfigFileLoader.class",
                "org/apache/catalina/loader/ParallelWebappClassLoader.class");
        writeText(home.resolve("hotwebs/nccloud/WEB-INF/web.xml"), "<web-app>nccloud.framework</web-app>");
        writeText(home.resolve("hotwebs/fbip/WEB-INF/web.xml"), "<web-app>nccloud.framework</web-app>");

        byte[] nccloudInitorBytes = compileSyntheticResourceInitor("nccloud");
        writeJarWithBytes(
                home.resolve("external/lib/pubplatform_baseLevel-1.jar"),
                "nccloud/framework/core/config/ResourceInitor.class",
                nccloudInitorBytes
        );

        UapHomeProfileDetector.ResourceInitorInfo fromJar =
                UapHomeProfileDetector.detectResourceInitorTargetApp(home, "nccloud");
        assertNotNull(fromJar);
        assertEquals("nccloud", fromJar.getTargetAppName());
        assertTrue(fromJar.getSourceLocation().contains("pubplatform_baseLevel-1.jar"));

        // Adding external/classes/nccloud/framework/core/config/ResourceInitor.class overrides the JAR (like fbip_v81_home)
        byte[] fbipInitorBytes = compileSyntheticResourceInitor("fbip");
        Path overrideClass = home.resolve("external/classes/nccloud/framework/core/config/ResourceInitor.class");
        Files.createDirectories(overrideClass.getParent());
        Files.write(overrideClass, fbipInitorBytes);

        UapHomeProfileDetector.ResourceInitorInfo fromExtClasses =
                UapHomeProfileDetector.detectResourceInitorTargetApp(home, "fbip");
        assertNotNull(fromExtClasses);
        assertEquals("fbip", fromExtClasses.getTargetAppName());
        assertEquals("external/classes", fromExtClasses.getSourceLocation());
    }

    @Test
    public void detectsSameNameDifferingJarsBetweenWebInfAndExternal() throws Exception {
        Path home = tempFolder.newFolder("mixed-jars-home").toPath();
        writeJarWithBytes(home.resolve("hotwebs/nccloud1/WEB-INF/lib/same.jar"), "a.class", new byte[]{1, 2});
        writeJarWithBytes(home.resolve("external/lib/same.jar"), "a.class", new byte[]{1, 2});
        writeJarWithBytes(home.resolve("hotwebs/nccloud1/WEB-INF/lib/diff.jar"), "b.class", new byte[]{1, 2, 3});
        writeJarWithBytes(home.resolve("external/lib/diff.jar"), "b.class", new byte[]{9, 8, 7, 6});
        writeJarWithBytes(home.resolve("hotwebs/nccloud1/WEB-INF/lib/webonly.jar"), "c.class", new byte[]{5});

        UapHomeProfileDetector.JarConflictSummary summary =
                UapHomeProfileDetector.detectWebInfExternalJarConflicts(home, "nccloud1");
        assertEquals(2, summary.getSameNameJarCount());
        assertEquals(1, summary.getDifferingJarCount());
        assertTrue(summary.hasConflicts());
        assertEquals(1, summary.getSampleNames().size());
        assertEquals("diff.jar", summary.getSampleNames().get(0));
    }

    private byte[] compileSyntheticResourceInitor(String appName) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);
        dos.writeInt(0xCAFEBABE);
        dos.writeShort(0);  // minor
        dos.writeShort(52); // Java 8 major
        // Constant pool (1..14)
        dos.writeShort(15);
        // #1 Utf8 this class name
        dos.writeByte(1); dos.writeUTF("nccloud/framework/core/config/ResourceInitor");
        // #2 Class -> #1
        dos.writeByte(7); dos.writeShort(1);
        // #3 Utf8 super class name
        dos.writeByte(1); dos.writeUTF("java/lang/Object");
        // #4 Class -> #3
        dos.writeByte(7); dos.writeShort(3);
        // #5 Utf8 method name
        dos.writeByte(1); dos.writeUTF("getJarFiles");
        // #6 Utf8 method descriptor
        dos.writeByte(1); dos.writeUTF("()[Ljava/io/File;");
        // #7 Utf8 "Code"
        dos.writeByte(1); dos.writeUTF("Code");
        // #8 Utf8 "hotwebs"
        dos.writeByte(1); dos.writeUTF("hotwebs");
        // #9 String -> #8
        dos.writeByte(8); dos.writeShort(8);
        // #10 Utf8 appName
        dos.writeByte(1); dos.writeUTF(appName);
        // #11 String -> #10
        dos.writeByte(8); dos.writeShort(10);
        // #12 Utf8 "WEB-INF"
        dos.writeByte(1); dos.writeUTF("WEB-INF");
        // #13 String -> #12
        dos.writeByte(8); dos.writeShort(12);
        // #14 Utf8 "nccloud" (decoy string like logger name)
        dos.writeByte(1); dos.writeUTF("nccloud");

        dos.writeShort(0x0021); // public super
        dos.writeShort(2);      // this_class
        dos.writeShort(4);      // super_class
        dos.writeShort(0);      // interfaces
        dos.writeShort(0);      // fields
        dos.writeShort(1);      // 1 method: getJarFiles
        dos.writeShort(0x0002); // private
        dos.writeShort(5);      // name "getJarFiles"
        dos.writeShort(6);      // descriptor
        dos.writeShort(1);      // 1 attribute: Code
        dos.writeShort(7);      // "Code"
        byte[] bytecode = new byte[]{
                0x12, 9,    // ldc "hotwebs"
                0x57,       // pop
                0x12, 11,   // ldc appName
                0x57,       // pop
                0x12, 13,   // ldc "WEB-INF"
                0x57,       // pop
                0x01,       // aconst_null
                (byte) 0xB0 // areturn
        };
        dos.writeInt(2 + 2 + 4 + bytecode.length + 2 + 2);
        dos.writeShort(2); // max_stack
        dos.writeShort(1); // max_locals
        dos.writeInt(bytecode.length);
        dos.write(bytecode);
        dos.writeShort(0); // exception_table_length
        dos.writeShort(0); // attributes_count
        dos.writeShort(0); // class attributes_count
        dos.flush();
        return baos.toByteArray();
    }

    private static void writeJarWithBytes(Path jarPath, String entryName, byte[] data) throws IOException {
        Files.createDirectories(jarPath.getParent());
        try (OutputStream fos = Files.newOutputStream(jarPath);
             JarOutputStream jos = new JarOutputStream(fos)) {
            JarEntry entry = new JarEntry(entryName);
            entry.setTime(0L);
            jos.putNextEntry(entry);
            jos.write(data);
            jos.closeEntry();
        }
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
