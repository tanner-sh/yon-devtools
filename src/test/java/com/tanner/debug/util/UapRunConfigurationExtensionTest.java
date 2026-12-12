package com.tanner.debug.util;

import com.intellij.execution.configurations.JavaParameters;
import com.tanner.base.UapHomeProfileDetector;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
