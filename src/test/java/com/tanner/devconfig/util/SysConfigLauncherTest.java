package com.tanner.devconfig.util;

import com.intellij.execution.configurations.GeneralCommandLine;
import com.intellij.openapi.util.SystemInfo;
import com.tanner.devconfig.util.SysConfigLauncher.ResolvedJdk;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SysConfigLauncherTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void rejectsMismatchedOsBundledUfjdkAndAcceptsMatchingJava8() throws Exception {
        Path mismatchedUfjdk = createFakeJdk(temporaryFolder.newFolder("win-on-unix-ufjdk").toPath(),
                "1.8.0_202", SystemInfo.isWindows ? "Linux" : "Windows");
        assertFalse(SysConfigLauncher.isBundledUfjdkCompatibleWithCurrentOs(mismatchedUfjdk));

        String currentOsName = SystemInfo.isWindows ? "Windows" : SystemInfo.isMac ? "Darwin" : "Linux";
        Path matchingUfjdk = createFakeJdk(temporaryFolder.newFolder("matching-ufjdk").toPath(),
                "1.8.0_462", currentOsName);
        assertTrue(SysConfigLauncher.isBundledUfjdkCompatibleWithCurrentOs(matchingUfjdk));

        ResolvedJdk jdk8 = SysConfigLauncher.inspectJdkDirectory(matchingUfjdk.toString(), "test-jdk8", 8);
        assertNotNull(jdk8);
        assertEquals(8, jdk8.getFeatureVersion());

        Path jdk21Dir = createFakeJdk(temporaryFolder.newFolder("jdk21").toPath(), "21.0.4", currentOsName);
        assertNull("JDK 21 must be rejected for SysConfig (-XX:MaxPermSize removed in JDK 17+)",
                SysConfigLauncher.inspectJdkDirectory(jdk21Dir.toString(), "test-jdk21", 11));
    }

    @Test
    public void extractsExplicitJavaHomeFromSysConfigScript() throws Exception {
        String currentOsName = SystemInfo.isWindows ? "Windows" : SystemInfo.isMac ? "Darwin" : "Linux";
        Path realJdk = createFakeJdk(temporaryFolder.newFolder("zulu8").toPath(), "1.8.0_462", currentOsName);

        Path homeDir = temporaryFolder.newFolder("ncc-home").toPath();
        Path binDir = Files.createDirectories(homeDir.resolve("bin"));
        Files.writeString(binDir.resolve("sysConfig.sh"),
                "#!/bin/sh\nexport JAVA_HOME=" + realJdk + "\ncd `dirname $0`\n",
                StandardCharsets.UTF_8);

        String extracted = SysConfigLauncher.extractScriptConfiguredJavaHome(homeDir);
        assertEquals(realJdk.toAbsolutePath().normalize().toString(), extracted);
    }

    @Test
    public void buildsCrossPlatformAntLauncherCommandLineWithWorkingDirInBin() throws Exception {
        String currentOsName = SystemInfo.isWindows ? "Windows" : SystemInfo.isMac ? "Darwin" : "Linux";
        Path jdkDir = createFakeJdk(temporaryFolder.newFolder("jdk8").toPath(), "1.8.0_392", currentOsName);
        Files.createDirectories(jdkDir.resolve("lib"));
        Files.writeString(jdkDir.resolve("lib/tools.jar"), "");

        Path homeDir = temporaryFolder.newFolder("nc65-home").toPath().toAbsolutePath().normalize();
        Files.createDirectories(homeDir.resolve("bin"));
        Files.createDirectories(homeDir.resolve("ant/lib"));
        Files.createDirectories(homeDir.resolve("lib"));
        Files.createDirectories(homeDir.resolve("ierp/bin"));
        Files.writeString(homeDir.resolve("bin/buildmisc.xml"), "<project/>");
        Files.writeString(homeDir.resolve("ant/lib/ant-launcher.jar"), "");
        Files.writeString(homeDir.resolve("starter.jar"), "");
        Files.writeString(homeDir.resolve("lib/cnytiruces.jar"), "");
        Files.writeString(homeDir.resolve("ierp/bin/jarversion.ini"), "login_v1.jar");

        ResolvedJdk resolvedJdk = SysConfigLauncher.inspectJdkDirectory(jdkDir.toString(), "unit-test", 8);
        assertNotNull(resolvedJdk);

        GeneralCommandLine cmd = SysConfigLauncher.buildCommandLine(homeDir, resolvedJdk);
        assertEquals(homeDir.resolve("bin").toFile(), cmd.getWorkDirectory());
        assertEquals(jdkDir.toString(), cmd.getEnvironment().get("JAVA_HOME"));
        assertEquals(homeDir.toString(), cmd.getEnvironment().get("NC_HOME"));

        List<String> params = cmd.getParametersList().getList();
        assertTrue(params.contains("-XX:MaxPermSize=256m"));
        assertTrue(params.contains("org.apache.tools.ant.launch.Launcher"));
        assertTrue("Missing applet login jar should trigger gen.Login.jar target before sysConfig",
                params.contains("gen.Login.jar"));
        assertTrue(params.contains("sysConfig"));
        assertTrue(params.contains("-Dnc.home=" + homeDir));
    }

    private Path createFakeJdk(Path root, String version, String osName) throws Exception {
        Path bin = Files.createDirectories(root.resolve("bin"));
        String exeName = SystemInfo.isWindows ? "java.exe" : "java";
        Path javaBin = bin.resolve(exeName);
        Files.writeString(javaBin, "#!/bin/sh\nexit 0\n", StandardCharsets.UTF_8);
        if (!SystemInfo.isWindows) {
            Files.setPosixFilePermissions(javaBin, Set.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE
            ));
        }
        Files.writeString(root.resolve("release"),
                "JAVA_VERSION=\"" + version + "\"\nOS_NAME=\"" + osName + "\"\n",
                StandardCharsets.UTF_8);
        return root;
    }
}
