package com.tanner.debug.util;

import com.intellij.execution.configurations.JavaParameters;
import com.tanner.base.UapHomeProfileDetector;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class UapRunConfigurationExtensionTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void consistencyCheckBlocksCrossHomeLibraryAndWorkingDirMismatches() throws Exception {
        Path homeA = createClassicHome("homeA", "nccloud", "fs");
        Path homeB = createClassicHome("homeB", "nccloud", "fs");

        String vmA = "-Dnc.runMode=develop -Dnc.server.location=\"" + homeA + "\"";

        // Matching Home A passes cleanly
        assertNull(UapRunConfigurationExtension.checkLaunchConsistency(
                homeA.toString(),
                "nccloud",
                true,
                homeA.toString(),
                vmA,
                CreatApplicationConfigurationUtil.SERVER_CLASS,
                Collections.singletonList(homeA.resolve("external/lib"))
        ));

        // Cross-Home library mismatch (Project Home = A, IDEA Libraries still point to Home B) -> BLOCKED!
        String libMismatch = UapRunConfigurationExtension.checkLaunchConsistency(
                homeA.toString(),
                "nccloud",
                true,
                homeA.toString(),
                vmA,
                CreatApplicationConfigurationUtil.SERVER_CLASS,
                Collections.singletonList(homeB.resolve("external/lib"))
        );
        assertNotNull(libMismatch);
        assertTrue(libMismatch.contains("依赖库"));

        // Working directory mismatch -> BLOCKED!
        String workDirMismatch = UapRunConfigurationExtension.checkLaunchConsistency(
                homeA.toString(),
                "nccloud",
                true,
                homeB.toString(),
                vmA,
                CreatApplicationConfigurationUtil.SERVER_CLASS,
                Collections.singletonList(homeA.resolve("external/lib"))
        );
        assertNotNull(workDirMismatch);
        assertTrue(workDirMismatch.contains("工作目录"));

        // Missing configured activeWebApp -> BLOCKED!
        String appMismatch = UapRunConfigurationExtension.checkLaunchConsistency(
                homeA.toString(),
                "nonexistent_app",
                true,
                homeA.toString(),
                vmA,
                CreatApplicationConfigurationUtil.SERVER_CLASS,
                Collections.singletonList(homeA.resolve("external/lib"))
        );
        assertNotNull(appMismatch);
        assertTrue(appMismatch.contains("nonexistent_app"));
    }

    @Test
    public void applyZeroMutationLaunchParametersPrependsRuntimeJarAndWrapsMainClass() throws Exception {
        Path home = createClassicHome("ncc2005", "nccloud", "fs");
        Path runtimeJar = tempFolder.newFile("uap-debug-runtime.jar").toPath();

        JavaParameters params = new JavaParameters();
        params.setMainClass(CreatApplicationConfigurationUtil.SERVER_CLASS);
        params.getClassPath().add(home.resolve("middleware/core.jar").toString());

        UapRunConfigurationExtension.applyZeroMutationLaunchParameters(
                params,
                runtimeJar,
                home,
                "nccloud",
                CreatApplicationConfigurationUtil.SERVER_CLASS
        );

        assertEquals(UapDebugRuntimeLocator.BOOTSTRAP_MAIN_CLASS, params.getMainClass());
        assertEquals(runtimeJar.toAbsolutePath().normalize().toString(), params.getClassPath().getPathList().get(0));
        assertEquals("nccloud", params.getVMParametersList().getPropertyValue(UapDebugRuntimeLocator.PROP_DELEGATE_APPS));
        assertEquals(home.toAbsolutePath().normalize().toString(),
                params.getVMParametersList().getPropertyValue(UapDebugRuntimeLocator.PROP_HOME));
        assertEquals(CreatApplicationConfigurationUtil.SERVER_CLASS,
                params.getVMParametersList().getPropertyValue(UapDebugRuntimeLocator.PROP_TARGET_MAIN));
    }

    @Test
    public void buildHotwebsPropertyValueFollowsSelectedApp() throws Exception {
        Path home = createClassicHome("fbip_v8", "nccloud", "nccloud1", "fs");
        UapHomeProfileDetector.UapHomeProfile profile = UapHomeProfileDetector.detect(home);

        assertEquals("nccloud1,fs", CreatApplicationConfigurationUtil.buildHotwebsPropertyValue(profile, "nccloud1"));
        assertEquals("nccloud,fs", CreatApplicationConfigurationUtil.buildHotwebsPropertyValue(profile, ""));
    }

    @Test
    public void consistencyCheckAcceptsFbip82SpringBootEffectiveRoot() throws Exception {
        Path outer = tempFolder.newFolder("fbip_v82").toPath();
        Path fbip = outer.resolve("fbip");
        Files.createDirectories(fbip.resolve("WEB-INF/classes/nccloud"));
        Files.write(fbip.resolve("WEB-INF/classes/nccloud/FBIPApplication.class"), new byte[]{1});

        assertNull(UapRunConfigurationExtension.checkLaunchConsistency(
                outer.toString(),
                "",
                true,
                fbip.toString(),
                "-Dnc.server.location=\"" + fbip + "\"",
                CreatApplicationConfigurationUtil.SPRING_BOOT_SERVER_CLASS,
                Collections.singletonList(fbip.resolve("WEB-INF/lib"))
        ));
    }

    @Test
    public void blocksSameHomeAppSwitchWithoutResyncAndWrongClasspathOrderR1() throws Exception {
        Path home = createClassicHome("v8-switch", "nccloud1", "nccloud2", "fs");
        writeJar(home.resolve("hotwebs/nccloud1/WEB-INF/lib/biz.jar"), "demo/A.class");
        writeJar(home.resolve("hotwebs/nccloud2/WEB-INF/lib/biz.jar"), "demo/A.class");
        writeJar(home.resolve("external/lib/old.jar"), "demo/Old.class");
        Files.createDirectories(home.resolve("external/classes"));

        String vmForWeb2 = "-Dnc.runMode=develop -Dnc.server.location=\"" + home + "\" -Duap.hotwebs=nccloud2,fs";

        // 1. Empty libraries -> BLOCKED
        String emptyLibErr = UapRunConfigurationExtension.checkLaunchConsistency(
                home.toString(), "nccloud2", true, home.toString(), vmForWeb2,
                CreatApplicationConfigurationUtil.SERVER_CLASS,
                Collections.emptyList(),
                null, null, null, Collections.emptyList()
        );
        assertNotNull(emptyLibErr);
        assertTrue(emptyLibErr.contains("尚未同步"));

        // 2. Synced nccloud1, then switched activeWebApp to nccloud2 ("sync later") -> BLOCKED by sync snapshot
        String staleSyncErr = UapRunConfigurationExtension.checkLaunchConsistency(
                home.toString(), "nccloud2", true, home.toString(), vmForWeb2,
                CreatApplicationConfigurationUtil.SERVER_CLASS,
                Arrays.asList(home.resolve("hotwebs/nccloud1/WEB-INF/lib"), home.resolve("external/lib")),
                home.toString(), "nccloud1", "true",
                Arrays.asList(home.resolve("hotwebs/nccloud1/WEB-INF/lib/biz.jar"), home.resolve("external/lib/old.jar"))
        );
        assertNotNull(staleSyncErr);
        assertTrue(staleSyncErr.contains("nccloud1") && staleSyncErr.contains("nccloud2"));

        // 3. Even without lastSyncedWebApp recorded, stale sibling nccloud1 root in libraries -> BLOCKED
        String staleRootErr = UapRunConfigurationExtension.checkLaunchConsistency(
                home.toString(), "nccloud2", true, home.toString(), vmForWeb2,
                CreatApplicationConfigurationUtil.SERVER_CLASS,
                Arrays.asList(home.resolve("hotwebs/nccloud1/WEB-INF/lib"), home.resolve("external/lib")),
                null, null, null,
                Arrays.asList(home.resolve("hotwebs/nccloud1/WEB-INF/lib/biz.jar"), home.resolve("external/lib/old.jar"))
        );
        assertNotNull(staleRootErr);
        assertTrue(staleRootErr.contains("残留旧调试应用"));

        // 4. Wrong precedence order in runtimeClassPath (external/lib before hotwebs/nccloud2/WEB-INF/lib) -> BLOCKED
        String orderErr = UapRunConfigurationExtension.checkLaunchConsistency(
                home.toString(), "nccloud2", true, home.toString(), vmForWeb2,
                CreatApplicationConfigurationUtil.SERVER_CLASS,
                Arrays.asList(home.resolve("hotwebs/nccloud2/WEB-INF/lib"), home.resolve("external/lib")),
                home.toString(), "nccloud2", "true",
                Arrays.asList(home.resolve("external/lib/old.jar"), home.resolve("hotwebs/nccloud2/WEB-INF/lib/biz.jar"))
        );
        assertNotNull(orderErr);
        assertTrue(orderErr.contains("顺序异常"));

        // 5. -Duap.hotwebs missing target app -> BLOCKED
        String hotwebsErr = UapRunConfigurationExtension.checkLaunchConsistency(
                home.toString(), "nccloud2", true, home.toString(),
                "-Dnc.server.location=\"" + home + "\" -Duap.hotwebs=nccloud1,fs",
                CreatApplicationConfigurationUtil.SERVER_CLASS,
                Arrays.asList(home.resolve("hotwebs/nccloud2/WEB-INF/lib"), home.resolve("external/lib")),
                home.toString(), "nccloud2", "true",
                Arrays.asList(home.resolve("hotwebs/nccloud2/WEB-INF/lib/biz.jar"), home.resolve("external/lib/old.jar"))
        );
        assertNotNull(hotwebsErr);
        assertTrue(hotwebsErr.contains("uap.hotwebs"));

        // 6. Properly resynced nccloud2 with right order passes cleanly
        assertNull(UapRunConfigurationExtension.checkLaunchConsistency(
                home.toString(), "nccloud2", true, home.toString(), vmForWeb2,
                CreatApplicationConfigurationUtil.SERVER_CLASS,
                Arrays.asList(home.resolve("hotwebs/nccloud2/WEB-INF/lib"), home.resolve("external/lib")),
                home.toString(), "nccloud2", "true",
                Arrays.asList(home.resolve("hotwebs/nccloud2/WEB-INF/lib/biz.jar"), home.resolve("external/lib/old.jar"))
        ));
    }

    @Test
    public void blocksLaunchWhenResourceInitorHardcodesDifferentAppR2() throws Exception {
        Path home = createClassicHome("v8-initor-mismatch", "nccloud", "nccloud1");
        byte[] nccloudInitor = compileSyntheticResourceInitor("nccloud");
        writeJarWithBytes(
                home.resolve("hotwebs/nccloud1/WEB-INF/lib/pubplatform_baseLevel-1.jar"),
                "nccloud/framework/core/config/ResourceInitor.class",
                nccloudInitor
        );
        writeJarWithBytes(
                home.resolve("external/lib/pubplatform_baseLevel-1.jar"),
                "nccloud/framework/core/config/ResourceInitor.class",
                nccloudInitor
        );

        // Selecting nccloud1 when ResourceInitor hardcodes nccloud -> BLOCKED (R2)!
        String mismatchErr = UapRunConfigurationExtension.checkLaunchConsistency(
                home.toString(), "nccloud1", true, home.toString(),
                "-Dnc.server.location=\"" + home + "\" -Duap.hotwebs=nccloud1",
                CreatApplicationConfigurationUtil.SERVER_CLASS,
                Arrays.asList(home.resolve("hotwebs/nccloud1/WEB-INF/lib"), home.resolve("external/lib")),
                home.toString(), "nccloud1", "true",
                Arrays.asList(home.resolve("hotwebs/nccloud1/WEB-INF/lib/pubplatform_baseLevel-1.jar"),
                        home.resolve("external/lib/pubplatform_baseLevel-1.jar"))
        );
        assertNotNull(mismatchErr);
        assertTrue(mismatchErr.contains("ResourceInitor"));
        assertTrue(mismatchErr.contains("nccloud"));
        assertTrue(mismatchErr.contains("nccloud1"));

        // Selecting nccloud matches ResourceInitor -> PASSES!
        assertNull(UapRunConfigurationExtension.checkLaunchConsistency(
                home.toString(), "nccloud", true, home.toString(),
                "-Dnc.server.location=\"" + home + "\" -Duap.hotwebs=nccloud",
                CreatApplicationConfigurationUtil.SERVER_CLASS,
                Collections.singletonList(home.resolve("external/lib")),
                home.toString(), "nccloud", "true",
                Collections.singletonList(home.resolve("external/lib/pubplatform_baseLevel-1.jar"))
        ));
    }

    @Test
    public void blocksLaunchWhenClassesOnlyAppLacksWebXmlR5() throws Exception {
        Path home = createClassicHome("classes-only-missing-webxml");
        Path patchClass = home.resolve("hotwebs/nccloud/WEB-INF/classes/demo/Patch.class");
        Files.createDirectories(patchClass.getParent());
        Files.write(patchClass, new byte[]{1, 2, 3});

        String err = UapRunConfigurationExtension.checkLaunchConsistency(
                home.toString(), "", true, home.toString(),
                "-Dnc.server.location=\"" + home + "\" -Duap.hotwebs=nccloud",
                CreatApplicationConfigurationUtil.SERVER_CLASS,
                Arrays.asList(home.resolve("hotwebs/nccloud/WEB-INF/classes"), home.resolve("external/lib")),
                home.toString(), "nccloud", "true",
                Arrays.asList(home.resolve("hotwebs/nccloud/WEB-INF/classes"), home.resolve("external/lib"))
        );
        assertNotNull(err);
        assertTrue(err.contains("WEB-INF/web.xml"));
    }

    private byte[] compileSyntheticResourceInitor(String appName) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);
        dos.writeInt(0xCAFEBABE);
        dos.writeShort(0);
        dos.writeShort(52);
        dos.writeShort(14);
        dos.writeByte(1); dos.writeUTF("nccloud/framework/core/config/ResourceInitor");
        dos.writeByte(7); dos.writeShort(1);
        dos.writeByte(1); dos.writeUTF("java/lang/Object");
        dos.writeByte(7); dos.writeShort(3);
        dos.writeByte(1); dos.writeUTF("getJarFiles");
        dos.writeByte(1); dos.writeUTF("()[Ljava/io/File;");
        dos.writeByte(1); dos.writeUTF("Code");
        dos.writeByte(1); dos.writeUTF("hotwebs");
        dos.writeByte(8); dos.writeShort(8);
        dos.writeByte(1); dos.writeUTF(appName);
        dos.writeByte(8); dos.writeShort(10);
        dos.writeByte(1); dos.writeUTF("WEB-INF");
        dos.writeByte(8); dos.writeShort(12);

        dos.writeShort(0x0021);
        dos.writeShort(2);
        dos.writeShort(4);
        dos.writeShort(0);
        dos.writeShort(0);
        dos.writeShort(1);
        dos.writeShort(0x0002);
        dos.writeShort(5);
        dos.writeShort(6);
        dos.writeShort(1);
        dos.writeShort(7);
        byte[] bytecode = new byte[]{
                0x12, 9, 0x57,
                0x12, 11, 0x57,
                0x12, 13, 0x57,
                0x01, (byte) 0xB0
        };
        dos.writeInt(2 + 2 + 4 + bytecode.length + 2 + 2);
        dos.writeShort(2);
        dos.writeShort(1);
        dos.writeInt(bytecode.length);
        dos.write(bytecode);
        dos.writeShort(0);
        dos.writeShort(0);
        dos.writeShort(0);
        dos.flush();
        return baos.toByteArray();
    }

    @Test
    public void blocksReversedWebInfClassesAndExternalClassesOrder() throws Exception {
        Path root = createClassicHome("classes-order", "nccloud");
        Path appClasses = root.resolve("hotwebs/nccloud/WEB-INF/classes");
        Path extClasses = root.resolve("external/classes");
        Files.createDirectories(appClasses);
        Files.createDirectories(extClasses);
        Files.write(appClasses.resolve("A.class"), "app".getBytes(StandardCharsets.UTF_8));
        Files.write(extClasses.resolve("A.class"), "ext".getBytes(StandardCharsets.UTF_8));

        // Reversed: external/classes BEFORE hotwebs/nccloud/WEB-INF/classes -> BLOCKED!
        String reversedErr = UapRunConfigurationExtension.checkLaunchConsistency(
                root.toString(), "nccloud", true, root.toString(),
                "-Duap.hotwebs=nccloud",
                CreatApplicationConfigurationUtil.SERVER_CLASS,
                Arrays.asList(appClasses, extClasses),
                null, null, null,
                Arrays.asList(extClasses, appClasses)
        );
        assertNotNull("Reversed classes precedence must be rejected", reversedErr);
        assertTrue(reversedErr.contains("顺序异常") && reversedErr.contains("external/classes"));

        // Correct order: hotwebs/nccloud/WEB-INF/classes BEFORE external/classes -> PASSES!
        assertNull(UapRunConfigurationExtension.checkLaunchConsistency(
                root.toString(), "nccloud", true, root.toString(),
                "-Duap.hotwebs=nccloud",
                CreatApplicationConfigurationUtil.SERVER_CLASS,
                Arrays.asList(appClasses, extClasses),
                null, null, null,
                Arrays.asList(appClasses, extClasses)
        ));

        // Single-sided classes directory (only appClasses) -> PASSES!
        assertNull(UapRunConfigurationExtension.checkLaunchConsistency(
                root.toString(), "nccloud", true, root.toString(),
                "-Duap.hotwebs=nccloud",
                CreatApplicationConfigurationUtil.SERVER_CLASS,
                Collections.singletonList(appClasses),
                null, null, null,
                Collections.singletonList(appClasses)
        ));
    }

    @Test
    public void blocksConflictingDuplicateJvmPropertiesAndMatchesLastWinsSemantics() throws Exception {
        // HotSpot JVM last-wins semantics for extractVmProperty
        assertEquals("fbip", UapRunConfigurationExtension.extractVmProperty(
                "-Duap.hotwebs=nccloud -Duap.hotwebs=fbip", "uap.hotwebs"));

        Path homeA = createClassicHome("dup-prop-a", "nccloud", "fbip");
        Path homeB = createClassicHome("dup-prop-b", "nccloud");

        // Conflicting duplicate -Duap.hotwebs -> BLOCKED!
        String dupHotwebsErr = UapRunConfigurationExtension.checkLaunchConsistency(
                homeA.toString(), "nccloud", true, homeA.toString(),
                "-Dnc.server.location=\"" + homeA + "\" -Duap.hotwebs=nccloud -Duap.hotwebs=fbip",
                CreatApplicationConfigurationUtil.SERVER_CLASS,
                Collections.singletonList(homeA.resolve("external/lib")),
                null, null, null, Collections.emptyList()
        );
        assertNotNull(dupHotwebsErr);
        assertTrue(dupHotwebsErr.contains("冲突的重复参数") && dupHotwebsErr.contains("uap.hotwebs"));

        // Conflicting duplicate -Dnc.server.location -> BLOCKED!
        String dupLocErr = UapRunConfigurationExtension.checkLaunchConsistency(
                homeA.toString(), "nccloud", true, homeA.toString(),
                "-Dnc.server.location=\"" + homeA + "\" -Dnc.server.location=\"" + homeB + "\" -Duap.hotwebs=nccloud",
                CreatApplicationConfigurationUtil.SERVER_CLASS,
                Collections.singletonList(homeA.resolve("external/lib")),
                null, null, null, Collections.emptyList()
        );
        assertNotNull(dupLocErr);
        assertTrue(dupLocErr.contains("冲突的重复参数") && dupLocErr.contains("nc.server.location"));

        // Identical duplicates -> PASSES!
        assertNull(UapRunConfigurationExtension.checkLaunchConsistency(
                homeA.toString(), "nccloud", true, homeA.toString(),
                "-Dnc.server.location=\"" + homeA + "\" -Duap.hotwebs=nccloud -Duap.hotwebs=nccloud",
                CreatApplicationConfigurationUtil.SERVER_CLASS,
                Collections.singletonList(homeA.resolve("external/lib")),
                null, null, null, Collections.emptyList()
        ));
    }

    private static void writeJar(Path jarPath, String entryName) throws IOException {
        writeJarWithBytes(jarPath, entryName, new byte[]{1, 2, 3});
    }

    private static void writeJarWithBytes(Path jarPath, String entryName, byte[] data) throws IOException {
        Files.createDirectories(jarPath.getParent());
        try (OutputStream fos = Files.newOutputStream(jarPath);
             JarOutputStream jos = new JarOutputStream(fos)) {
            jos.putNextEntry(new JarEntry(entryName));
            jos.write(data);
            jos.closeEntry();
        }
    }

    private Path createClassicHome(String name, String... webapps) throws IOException {
        Path home = tempFolder.newFolder(name).toPath();
        Path tcsrc = home.resolve("middleware/tcsrc.jar");
        Files.createDirectories(tcsrc.getParent());
        try (OutputStream fos = Files.newOutputStream(tcsrc);
             JarOutputStream jos = new JarOutputStream(fos)) {
            jos.putNextEntry(new JarEntry("org/apache/tomcat/util/file/ConfigFileLoader.class"));
            jos.write(new byte[]{1});
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("org/apache/catalina/loader/ParallelWebappClassLoader.class"));
            jos.write(new byte[]{1});
            jos.closeEntry();
        }
        Files.createDirectories(home.resolve("external/lib"));
        for (String app : webapps) {
            Path webXml = home.resolve("hotwebs/" + app + "/WEB-INF/web.xml");
            Files.createDirectories(webXml.getParent());
            String content = "fs".equals(app) ? "<web-app/>" : "<web-app>nccloud.framework</web-app>";
            Files.write(webXml, content.getBytes(StandardCharsets.UTF_8));
        }
        return home;
    }
}
