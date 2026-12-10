package com.tanner.bip.yms;

import org.junit.Assert;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Map;

public class YmsRunConfigGeneratorTest {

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
}
