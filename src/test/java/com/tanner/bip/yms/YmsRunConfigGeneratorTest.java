package com.tanner.bip.yms;

import com.intellij.execution.ShortenCommandLine;
import com.tanner.bip.config.BipProjectSdkHelper;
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
        Assert.assertTrue(vm.contains("-Dsun.stdout.encoding=UTF-8"));
        Assert.assertTrue(vm.contains("-Dstdout.encoding=UTF-8"));
        Assert.assertTrue(vm.contains("-Djavax.net.ssl.trustStore=\"/tmp/my project/yms-home/cacerts\""));
        Assert.assertEquals(ShortenCommandLine.ARGS_FILE, YmsRunConfigGenerator.resolveShortenCommandLine(21));
        Assert.assertEquals(ShortenCommandLine.ARGS_FILE, YmsRunConfigGenerator.resolveShortenCommandLine(17));
        Assert.assertEquals(ShortenCommandLine.CLASSPATH_FILE, YmsRunConfigGenerator.resolveShortenCommandLine(8));
        Assert.assertTrue(vm.contains("-Dserver.port=62871"));
        Assert.assertTrue(vm.contains("-Duse_local_conf=true"));
        Assert.assertTrue(vm.contains("-Drdbga=bW9kQSwvbW9kQUAxOTIuMTY4LjEuMjA6NjI4NzE="));
        Assert.assertTrue(vm.contains("--add-opens java.base/java.lang=ALL-UNNAMED"));

        Map<String, String> env = YmsRunConfigGenerator.buildEnvironmentVariables(params);
        Assert.assertEquals("dev", env.get("mw_profiles_active"));
        Assert.assertEquals("debugging", env.get("YDS_STATE"));
        Assert.assertEquals("ak-123", env.get("access.key"));
        Assert.assertFalse(
                "access.secret must be injected at runtime via YmsSecretProgramPatcher, never persisted in plain text",
                env.containsKey("access.secret")
        );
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
    public void parsesReleaseFileFeatureVersionsAndDetectsV5V6VsLegacyJdk8Projects() throws Exception {
        Assert.assertEquals(Integer.valueOf(8), BipProjectSdkHelper.INSTANCE.parseJavaFeatureVersion("1.8.0_514"));
        Assert.assertEquals(Integer.valueOf(21), BipProjectSdkHelper.INSTANCE.parseJavaFeatureVersion("21.0.13.1"));

        Path jdk21Home = tempFolder.newFolder("zulu-21").toPath();
        Files.writeString(jdk21Home.resolve("release"), "JAVA_VERSION=\"21.0.13.1\"\n", StandardCharsets.UTF_8);
        Assert.assertEquals(Integer.valueOf(21), BipProjectSdkHelper.INSTANCE.readJdkFeatureFromReleaseFile(jdk21Home));

        kotlin.Pair<Path, Integer> picked = BipProjectSdkHelper.INSTANCE.pickPreferredJdk17Plus(List.of(
                new kotlin.Pair<>(Paths.get("/jvm/jdk-17"), 17),
                new kotlin.Pair<>(Paths.get("/jvm/jdk-25"), 25),
                new kotlin.Pair<>(jdk21Home, 21)
        ));
        Assert.assertNotNull(picked);
        Assert.assertEquals(jdk21Home, picked.getFirst());
        Assert.assertEquals(Integer.valueOf(21), picked.getSecond());

        // V5/V6 pom requires JDK 17/21
        Assert.assertTrue(BipProjectSdkHelper.INSTANCE.pomRequiresJdk17Plus(
                "<project><parent><artifactId>yonbip-eco-parent</artifactId><version>5.0.0.0-RELEASE</version></parent></project>"
        ));
        Assert.assertTrue(BipProjectSdkHelper.INSTANCE.pomRequiresJdk17Plus(
                "<project><properties><yms.version>25.7.0-RELEASE</yms.version></properties></project>"
        ));

        // Legacy R5 / 8.2.x Java 8 pom must NOT falsely require JDK 17/21, and JDK 8 LaunchParameters must omit --add-opens
        Assert.assertFalse(BipProjectSdkHelper.INSTANCE.pomRequiresJdk17Plus(
                "<project><properties><yms.version>8.2.95-RELEASE</yms.version><maven.compiler.source>8</maven.compiler.source></properties></project>"
        ));
        YmsRunConfigGenerator.LaunchParameters jdk8Params = new YmsRunConfigGenerator.LaunchParameters(
                Paths.get("/tmp/yms-home"),
                Paths.get("/tmp/yms-home/.libraryProjects.list"),
                "127.0.0.1",
                62871,
                "dev",
                "ak",
                "sk",
                "8.2.95-RELEASE",
                List.of("legacy-mod"),
                "",
                8
        );
        String jdk8Vm = YmsRunConfigGenerator.buildVmParameters(jdk8Params);
        Assert.assertFalse(jdk8Vm.contains("--add-opens"));
        Assert.assertFalse(jdk8Vm.contains("--add-exports"));
    }

    @Test
    public void replacesSingleModuleMakeWithMakeProjectBeforeRunAndMergesLoginShellPath() {
        com.intellij.compiler.options.CompileStepBeforeRun.MakeBeforeRunTask singleModuleMake =
                new com.intellij.compiler.options.CompileStepBeforeRun.MakeBeforeRunTask();
        List<com.intellij.execution.BeforeRunTask<?>> updated =
                YmsRunConfigGenerator.configureMakeProjectBeforeRunTasks(List.of(singleModuleMake));

        Assert.assertEquals(1, updated.size());
        Assert.assertEquals(
                com.intellij.compiler.options.MakeProjectStepBeforeRun.ID,
                updated.get(0).getProviderId()
        );
        Assert.assertTrue(updated.get(0).isEnabled());

        String mergedPath = com.tanner.bip.deps.BipMavenRunner.buildMergedEnvPath(
                Paths.get("/Library/Java/JavaVirtualMachines/zulu-21.jdk/Contents/Home"),
                "/Users/demo/.sdkman/candidates/maven/current/bin:/opt/homebrew/bin",
                "/usr/bin:/bin",
                false
        );
        List<String> parts = Arrays.asList(mergedPath.split(java.io.File.pathSeparator));
        Assert.assertEquals(
                "/Library/Java/JavaVirtualMachines/zulu-21.jdk/Contents/Home/bin",
                parts.get(0)
        );
        Assert.assertTrue(parts.contains("/Users/demo/.sdkman/candidates/maven/current/bin"));
        Assert.assertTrue(parts.contains("/opt/homebrew/bin"));
        Assert.assertTrue(parts.contains("/usr/local/bin"));
        Assert.assertEquals("Merged PATH must deduplicate entries", parts.size(), parts.stream().distinct().count());
    }

    @Test
    public void verifiesSavedRunConfigurationBoundScopeOnEveryLaunch() throws Exception {
        Path ymsHome = tempFolder.newFolder("saved-yms-home").toPath();
        Path configDir = Files.createDirectories(ymsHome.resolve("config"));

        com.google.gson.JsonObject routeA = com.google.gson.JsonParser.parseString(
                "{\"modA\":{\"context\":\"/modA\",\"ip_nodes\":[\"127.0.0.1:62871\"]}}"
        ).getAsJsonObject();
        Map<String, com.google.gson.JsonElement> consoleA = YmsConfigSyncService.parseConsoleConfigResponse("""
                {
                  "module_config.json": {"env": "A"},
                  "yms_middleware.json": {"redis": "a"},
                  "yonbip_config.json": {"tenant": "a"}
                }
                """);
        YmsConfigSyncService.writeScopedIpNodeMapping(configDir, "https://env-a.yonyoucloud.com", "dev", routeA);
        YmsConfigSyncService.writeScopedConsoleConfigs(configDir, "https://env-a.yonyoucloud.com", "dev", consoleA);

        YmsRunConfigGenerator.LaunchParameters savedParams = new YmsRunConfigGenerator.LaunchParameters(
                ymsHome,
                ymsHome.resolve(".libraryProjects.list"),
                "127.0.0.1",
                62871,
                "dev",
                "ak",
                "sk",
                "25.7.0-RELEASE",
                List.of("modA"),
                "",
                21,
                "https://env-a.yonyoucloud.com"
        );
        Map<String, String> savedEnvs = YmsRunConfigGenerator.buildEnvironmentVariables(savedParams);
        Assert.assertEquals("https://env-a.yonyoucloud.com|dev", savedEnvs.get(YmsRunConfigGenerator.BOUND_SCOPE_ENV_KEY));

        // 1. Matching project settings & matching configDir scope -> allowed to launch
        YmsRunConfigGenerator.verifyPreLaunchEnvironment(ymsHome, savedEnvs, "https://env-a.yonyoucloud.com/", "dev");

        // 2. Project settings switched to env-b without updating the saved Run Configuration -> BLOCKED!
        try {
            YmsRunConfigGenerator.verifyPreLaunchEnvironment(ymsHome, savedEnvs, "https://env-b.yonyoucloud.com", "dev");
            Assert.fail("Expected BusinessException when project origin changed after Run Configuration was saved");
        } catch (com.tanner.base.BusinessException expected) {
            Assert.assertTrue(expected.getMessage().contains("不一致"));
        }

        // 3. Project settings switched to prod envCode -> BLOCKED!
        try {
            YmsRunConfigGenerator.verifyPreLaunchEnvironment(ymsHome, savedEnvs, "https://env-a.yonyoucloud.com", "prod");
            Assert.fail("Expected BusinessException when project envCode changed after Run Configuration was saved");
        } catch (com.tanner.base.BusinessException expected) {
            Assert.assertTrue(expected.getMessage().contains("不一致"));
        }

        // 4. On-disk configDir subsequently overwritten with env-b configs while saved Run Config is still env-a -> BLOCKED!
        YmsConfigSyncService.writeScopedIpNodeMapping(configDir, "https://env-b.yonyoucloud.com", "dev", routeA);
        try {
            YmsRunConfigGenerator.verifyPreLaunchEnvironment(ymsHome, savedEnvs, "https://env-a.yonyoucloud.com", "dev");
            Assert.fail("Expected BusinessException when on-disk configDir was synced to another environment");
        } catch (com.tanner.base.BusinessException expected) {
            Assert.assertTrue(expected.getMessage().contains("不一致"));
        }
    }

    @Test
    public void rejectsProfileMismatchEvenWithMatchingBoundScopeAndStrictModuleResolution() throws Exception {
        // P2-13: Bound scope + project + disk are all dev, but mw_profiles_active was manually changed to prod -> BLOCKED!
        Path ymsHome = tempFolder.newFolder("profile-mismatch-home").toPath();
        Path configDir = Files.createDirectories(ymsHome.resolve("config"));
        com.google.gson.JsonObject routeA = com.google.gson.JsonParser.parseString(
                "{\"modA\":{\"context\":\"/modA\",\"ip_nodes\":[\"127.0.0.1:62871\"]}}"
        ).getAsJsonObject();
        Map<String, com.google.gson.JsonElement> consoleA = YmsConfigSyncService.parseConsoleConfigResponse("""
                {
                  "module_config.json": {"env": "dev"},
                  "yms_middleware.json": {"redis": "dev"},
                  "yonbip_config.json": {"tenant": "dev"}
                }
                """);
        YmsConfigSyncService.writeScopedIpNodeMapping(configDir, "https://env-a.yonyoucloud.com", "dev", routeA);
        YmsConfigSyncService.writeScopedConsoleConfigs(configDir, "https://env-a.yonyoucloud.com", "dev", consoleA);

        Map<String, String> tamperedEnvs = new java.util.LinkedHashMap<>();
        tamperedEnvs.put(YmsRunConfigGenerator.BOUND_SCOPE_ENV_KEY, "https://env-a.yonyoucloud.com|dev");
        tamperedEnvs.put("mw_profiles_active", "prod");
        tamperedEnvs.put("YMS_ENABLE_MODULE", "modA");

        try {
            YmsRunConfigGenerator.verifyPreLaunchEnvironment(ymsHome, tamperedEnvs, "https://env-a.yonyoucloud.com", "dev");
            Assert.fail("Expected BusinessException when mw_profiles_active=prod disagrees with boundScope=dev");
        } catch (com.tanner.base.BusinessException expected) {
            Assert.assertTrue(expected.getMessage().contains("mw_profiles_active"));
        }

        // Missing mw_profiles_active must also be blocked
        Map<String, String> missingProfileEnvs = new java.util.LinkedHashMap<>(tamperedEnvs);
        missingProfileEnvs.remove("mw_profiles_active");
        try {
            YmsRunConfigGenerator.verifyPreLaunchEnvironment(ymsHome, missingProfileEnvs, "https://env-a.yonyoucloud.com", "dev");
            Assert.fail("Expected BusinessException when mw_profiles_active is missing");
        } catch (com.tanner.base.BusinessException expected) {
            Assert.assertTrue(expected.getMessage().contains("mw_profiles_active"));
        }

        // P2-21: Selected modules not found on disk must NEVER widen to all deployed modules
        List<YmsHomeDeployService.DeployedYmsModule> deployed = List.of(
                new YmsHomeDeployService.DeployedYmsModule("mod-b", "/mod-b", ymsHome.resolve("modules/mod-b"))
        );
        try {
            YmsHomeDeployService.resolveSelectedDeployedModules(deployed, List.of("mod-a"));
            Assert.fail("Expected BusinessException when requested mod-a is absent");
        } catch (com.tanner.base.BusinessException expected) {
            Assert.assertTrue(expected.getMessage().contains("mod-a"));
        }
        try {
            YmsHomeDeployService.resolveSelectedDeployedModules(deployed, List.of("mod-b", "mod-missing"));
            Assert.fail("Expected BusinessException on partial match with missing module");
        } catch (com.tanner.base.BusinessException expected) {
            Assert.assertTrue(expected.getMessage().contains("mod-missing"));
        }
        // Empty selection (explicit full scope) returns all deployed
        Assert.assertEquals(1, YmsHomeDeployService.resolveSelectedDeployedModules(deployed, List.of()).size());
        // Exact match returns matched module
        Assert.assertEquals("mod-b", YmsHomeDeployService.resolveSelectedDeployedModules(deployed, List.of("mod-b")).get(0).getName());
    }
}
