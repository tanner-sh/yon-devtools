package com.tanner.bip.yms;

import com.tanner.bip.deps.BipMavenRunner;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

public class YmsRunConfigGeneratorTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void buildsJdk21VmParametersAndEnvironmentMap() {
        YmsRunConfigGenerator.LaunchParameters params = new YmsRunConfigGenerator.LaunchParameters(
                Paths.get("/tmp/my project/yms-home"),
                Paths.get("/tmp/my project/yms-home/.libraryProjects.list"),
                "192.168.1.20",
                62871,
                "dev",
                "ak-123",
                "sk-456",
                "8.2.95-RELEASE",
                Arrays.asList("modA", "modB"),
                "bW9kQSwvbW9kQUAxOTIuMTY4LjEuMjA6NjI4NzE=",
                21
        );

        String vm = YmsRunConfigGenerator.buildVmParameters(params);
        Assert.assertTrue(vm.contains("-Dfile.encoding=UTF-8"));
        Assert.assertTrue(vm.contains("-Djavax.net.ssl.trustStore=\"/tmp/my project/yms-home/cacerts\""));
        Assert.assertTrue(vm.contains("-Dserver.port=62871"));
        Assert.assertTrue(vm.contains("-Duse_local_conf=true"));
        Assert.assertTrue(vm.contains("-Drdbga=bW9kQSwvbW9kQUAxOTIuMTY4LjEuMjA6NjI4NzE="));
        Assert.assertTrue(vm.contains("--add-opens java.base/java.lang=ALL-UNNAMED"));

        Map<String, String> env = YmsRunConfigGenerator.buildEnvironmentVariables(params);
        Assert.assertEquals("dev", env.get("mw_profiles_active"));
        Assert.assertEquals("debugging", env.get("YDS_STATE"));
        Assert.assertEquals("ak-123", env.get("access.key"));
        Assert.assertEquals("sk-456", env.get("access.secret"));
        Assert.assertEquals("modA,modB", env.get("YMS_ENABLE_MODULE"));
        Assert.assertEquals("modA,modB", env.get("yms_enable_module"));
    }

    @Test
    public void detectsLegacyLocalConfThresholdCorrectly() {
        Assert.assertTrue(YmsRunConfigGenerator.requiresLegacyLocalConfFlag("8.2.99-RELEASE"));
        Assert.assertFalse(YmsRunConfigGenerator.requiresLegacyLocalConfFlag("8.2.100-RELEASE"));
        Assert.assertFalse(YmsRunConfigGenerator.requiresLegacyLocalConfFlag("25.7.0-RELEASE"));
    }

    @Test
    public void parsesReleaseFileFeatureVersionsAndPrefersJdk21OverJdk8() throws Exception {
        Assert.assertEquals(Integer.valueOf(8), BipMavenRunner.INSTANCE.parseJavaFeatureVersion$uap_dev("1.8.0_514"));
        Assert.assertEquals(Integer.valueOf(21), BipMavenRunner.INSTANCE.parseJavaFeatureVersion$uap_dev("21.0.13.1"));

        Path jdk21Home = tempFolder.newFolder("zulu-21").toPath();
        Files.writeString(jdk21Home.resolve("release"), "JAVA_VERSION=\"21.0.13.1\"\n", StandardCharsets.UTF_8);
        Assert.assertEquals(Integer.valueOf(21), BipMavenRunner.INSTANCE.readJdkFeatureFromReleaseFile$uap_dev(jdk21Home));

        kotlin.Pair<Path, Integer> picked = BipMavenRunner.INSTANCE.pickPreferredJdk17Plus$uap_dev(List.of(
                new kotlin.Pair<>(Paths.get("/jvm/jdk-17"), 17),
                new kotlin.Pair<>(Paths.get("/jvm/jdk-25"), 25),
                new kotlin.Pair<>(jdk21Home, 21)
        ));
        Assert.assertNotNull(picked);
        Assert.assertEquals(jdk21Home, picked.getFirst());
        Assert.assertEquals(Integer.valueOf(21), picked.getSecond());
    }
}
