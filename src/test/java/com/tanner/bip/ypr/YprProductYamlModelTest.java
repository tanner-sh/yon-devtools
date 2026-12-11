package com.tanner.bip.ypr;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class YprProductYamlModelTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void roundTripsProductYamlAndDistinguishesV5AndV6Rules() {
        YprProductYamlModel.YprProductConfig config = new YprProductYamlModel.YprProductConfig();
        config.setCode("c-yonbip-fi-custom");
        config.setName("财务客开产品盘");
        YprProductYamlModel.applyPresetToConfig(
                config,
                YprProductYamlModel.YprPlatformGeneration.V5_2507,
                YprProductYamlModel.YprProductLinePreset.CUSTOM_DEV
        );
        assertEquals("c.5.0.2507", config.getShowVersion());
        assertEquals("c", config.getProductLineCode());
        assertFalse(config.getNeedMultilang());
        assertFalse(YprProductYamlModel.isAfter2605(config.getShowVersion()));
        assertEquals("10405002507", YprProductYamlModel.computeInnerCode("c.5.0.2507", "c"));
        assertEquals("10305002507", YprProductYamlModel.computeInnerCode("p.5.0.2507", "p"));
        assertEquals("10505002507", YprProductYamlModel.computeInnerCode("i.5.0.2507", "i"));
        assertEquals("0403062407", YprProductYamlModel.computeInnerCode("c.V3.R6_2407", "c"));
        assertEquals("0303062407", YprProductYamlModel.computeInnerCode("p.V3.R6_2407", "p"));
        assertEquals("0503062407", YprProductYamlModel.computeInnerCode("i.V3.R6_2407", "i"));

        YprProductYamlModel.applyPresetToConfig(
                config,
                YprProductYamlModel.YprPlatformGeneration.V6_2605,
                YprProductYamlModel.YprProductLinePreset.CUSTOM_DEV
        );
        assertEquals("c.6.0.2605", config.getShowVersion());
        assertTrue(config.getNeedMultilang());
        assertTrue(YprProductYamlModel.isAfter2605(config.getShowVersion()));
        assertEquals("10406002605", YprProductYamlModel.computeInnerCode("c.6.0.2605", "c"));
        assertEquals("10306002605", YprProductYamlModel.computeInnerCode("p.6.0.2605", "p"));
        assertEquals("10506002605", YprProductYamlModel.computeInnerCode("i.6.0.2605", "i"));

        config.getYmsConfig().setYmsConsoleUrl("https://yms.yonyoucloud.com");
        config.getYmsConfig().setYmsConsoleEnv("test");
        config.getYmsConfig().setYmsConsoleTenantId("tenant-001");
        config.getDependencies().add(new YprProductYamlModel.YprDependencyItem(
                "yonbip-fi-arap", "应付扩展", "APPLICATION", "", "", "", "", "", "", 0, true
        ));

        String yamlText = YprProductYamlModel.toYaml(config);
        assertTrue(yamlText.contains("code: c-yonbip-fi-custom"));
        assertTrue(yamlText.contains("needMultilang: true"));
        assertTrue(yamlText.contains("authenticationMethod: AKAS"));

        YprProductYamlModel.YprProductConfig loaded = YprProductYamlModel.fromYaml(yamlText);
        assertEquals("c-yonbip-fi-custom", loaded.getCode());
        assertEquals("c.6.0.2605", loaded.getShowVersion());
        assertTrue(loaded.getNeedMultilang());
        assertEquals("AKAS", loaded.getYmsConfig().getAuthenticationMethod());
        assertEquals(1, loaded.getDependencies().size());
        assertEquals("c", loaded.getDependencies().get(0).getProductLine());
    }

    @Test
    public void validatesProductLinePrefixAndNormalizesV5VsV6SerialNumbers() {
        assertNull(YprProductYamlModel.validateVersionAndProductLine("c.5.0.2507", "c"));
        assertNull(YprProductYamlModel.validateVersionAndProductLine("p.6.0.2605", "p"));
        assertNotNull(YprProductYamlModel.validateVersionAndProductLine("c.5.0.2507", "p"));

        // V5 underscore package filename vs V6 dot package filename vs plain serial number
        assertEquals(
                "25090101",
                YprProductYamlModel.normalizeBaselineSerialNum("c-demo_c.5.0.2507_25090101.tar.gz", "c.5.0.2507")
        );
        assertEquals(
                "26080102",
                YprProductYamlModel.normalizeBaselineSerialNum("c-demo_c.6.0.2605.26080102.tar.gz", "c.6.0.2605")
        );
        assertEquals(
                "26080102",
                YprProductYamlModel.normalizeBaselineSerialNum("26080102", "c.6.0.2605")
        );
    }

    @Test
    public void initializesStandardXmlAndMigratesLegacyProperties() throws Exception {
        Path ws = tempFolder.newFolder("demo_bipv5").toPath();
        Path legacyDisc = Files.createDirectories(ws.resolve("disks/legacy-disc"));
        Files.writeString(
                legacyDisc.resolve("product.properties"),
                """
                product.code=c-legacy-bip-disc
                product.name=旧版迁移盘
                showVersion=c.5.0.2507
                ymsConsoleUrl=https://yms.example.com
                modules=mod-be-a, mod-fe-b
                """,
                StandardCharsets.UTF_8
        );

        Path discDir = YprProductYamlModel.ensureDiscLayout(ws, "legacy-disc", null);
        assertTrue(Files.isDirectory(discDir.resolve("package")));
        assertTrue(Files.isDirectory(discDir.resolve("scripts")));
        assertTrue(Files.isDirectory(discDir.resolve("products")));
        assertTrue(Files.isDirectory(discDir.resolve("output")));
        assertTrue(Files.isRegularFile(discDir.resolve("product.yaml")));

        Path standardXml = discDir.resolve("setup/deploy/standard.xml");
        assertTrue(Files.isRegularFile(standardXml));
        String xmlBefore = Files.readString(standardXml, StandardCharsets.UTF_8);
        assertTrue(xmlBefore.contains("<module name=\"mod-be-a\""));

        // Incremental append preserves existing modules and adds new module
        YprProductYamlModel.ensureStandardDeploymentXml(discDir, List.of("mod-be-a", "mod-be-new"));
        String xmlAfter = Files.readString(standardXml, StandardCharsets.UTF_8);
        assertTrue(xmlAfter.contains("mod-be-a"));
        assertTrue(xmlAfter.contains("mod-be-new"));

        // Default guess from workspace name containing 'bipv5' chooses V5 (5.0.2507)
        YprProductYamlModel.YprProductConfig guessed =
                YprProductYamlModel.createPresetDiscConfig("c-demo", ws.getFileName().toString());
        assertEquals("c.5.0.2507", guessed.getShowVersion());
        assertFalse(guessed.getNeedMultilang());
    }

    @Test
    public void migratesLegacyDiskApplicationPropertiesAndRendersV1CompatibleProperties() throws Exception {
        Path ws = tempFolder.newFolder("legacy_disk_ws").toPath();
        Files.createDirectories(ws.resolve("disk/setup/deploy"));
        Files.writeString(
                ws.resolve("disk/application.properties"),
                """
                yms.console.url=http://192.0.2.10/confcenter/
                yms.console.env=dev
                yms.console.accessKey=ak-demo
                yms.console.accessSecret=sk-demo
                productLine=c
                productLineName=客开产品
                domain=udm-domain
                domainName=客开领域
                subDomain=udm
                subDomainName=客开产品
                productName=i-fi-demo
                productCode=i-fi-demo
                address=/
                majorVersion=V3
                version=R6_2407
                innerCode=0403062407
                description=测试盘
                """,
                StandardCharsets.UTF_8
        );
        Files.writeString(
                ws.resolve("disk/setup/deploy/standard.xml"),
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <deployments>
                  <deployment name="i-fi-demo" description="i-fi-demo">
                    <baseImage>java:jdk21-alpine</baseImage>
                    <cmd>/app/bin/server run</cmd>
                    <modules><module name="i-fi-demo" description="i-fi-demo"/></modules>
                  </deployment>
                </deployments>
                """,
                StandardCharsets.UTF_8
        );

        Path discDir = YprProductYamlModel.ensureDiscLayout(ws, "i-fi-demo", null);
        YprProductYamlModel.YprProductConfig cfg = YprProductYamlModel.loadDiscConfig(discDir);
        assertEquals("i-fi-demo", cfg.getCode());
        assertEquals("c.V3.R6_2407", cfg.getShowVersion());
        assertEquals("c", cfg.getProductLineCode());
        assertEquals("客开产品", cfg.getProductLine());
        assertEquals("udm-domain", cfg.getDomainCloud());
        assertEquals("udm", cfg.getDomain());
        assertNull(YprProductYamlModel.validateVersionAndProductLine(cfg.getShowVersion(), cfg.getProductLineCode()));

        // Verify disk/setup/deploy/standard.xml was copied with jdk21-alpine preserved
        String stdXml = Files.readString(discDir.resolve("setup/deploy/standard.xml"), StandardCharsets.UTF_8);
        assertTrue(stdXml.contains("java:jdk21-alpine"));

        // Verify dual application.properties generation with yms.config.path when setup/yms.json exists
        Path ymsJson = discDir.resolve("setup/yms.json");
        Files.writeString(ymsJson, "{}", StandardCharsets.UTF_8);
        YprProductYamlModel.saveDiscConfig(discDir, cfg);
        String renderedProps = Files.readString(discDir.resolve("application.properties"), StandardCharsets.UTF_8);
        assertTrue(renderedProps.contains("yms.config.path="));
        assertTrue(renderedProps.contains("majorVersion=V3"));
        assertTrue(renderedProps.contains("version=R6_2407"));
        assertTrue(renderedProps.contains("innerCode=0403062407"));
    }

    @Test
    public void previewDiscConfigDoesNotCreateDiscDirectoryOnDisk() throws Exception {
        Path ws = tempFolder.newFolder("lazy_disc_ws").toPath();
        YprProductYamlModel.YprProductConfig preview = YprProductYamlModel.previewDiscConfig(ws, "c-lazy-demo", null);
        assertEquals("c-lazy-demo", preview.getCode());
        assertFalse("previewDiscConfig must not create disks/ on disk", Files.exists(ws.resolve("disks")));
    }

    @Test
    public void parsesMultiLineFlowSequencesInYoncodeGeneratedProductYaml() {
        String emptyFlowDepsYaml = """
                code: i-fi-fi-qsjk
                name: i-fi-fi-qsjk
                description: 描述信息
                showVersion: i.R6_2407
                productLineCode: i
                productLine: 行业产品
                domainCloud: ''
                domainCloudName: ''
                domain: udm-domain
                domainName: 客开领域
                address: /
                needMultilang: false
                ymsConfig:
                  ymsConsoleUrl: http://10.16.53.50/confcenter/
                  ymsConsoleEnv: dev
                  ymsConsoleAccessKey: ak-demo
                  ymsConsoleAccessSecret: sk-demo
                  ymsConsoleTenantId: ''
                  authenticationMethod: AKAS
                dependencies: [
                  ]
                """;
        YprProductYamlModel.YprProductConfig parsedEmpty = YprProductYamlModel.fromYaml(emptyFlowDepsYaml);
        assertEquals("i-fi-fi-qsjk", parsedEmpty.getCode());
        assertEquals("i.R6_2407", parsedEmpty.getShowVersion());
        assertEquals("http://10.16.53.50/confcenter/", parsedEmpty.getYmsConfig().getYmsConsoleUrl());
        assertTrue(parsedEmpty.getDependencies().isEmpty());

        String multiLineFlowItemsYaml = """
                code: i-fi-fi-qsjk
                name: 清算接口
                showVersion: i.5.0.2507
                dependencies: [
                  {
                    code: i-fi-fi-qsjk,
                    name: "清算后端 [WAR]",
                    installFlag: true
                  },
                  { code: i-fi-fi-qsjk-scripts, name: 清算脚本, installFlag: false }
                ]
                """;
        YprProductYamlModel.YprProductConfig parsedItems = YprProductYamlModel.fromYaml(multiLineFlowItemsYaml);
        assertEquals(2, parsedItems.getDependencies().size());
        assertEquals("i-fi-fi-qsjk", parsedItems.getDependencies().get(0).getCode());
        assertEquals("清算后端 [WAR]", parsedItems.getDependencies().get(0).getName());
        assertTrue(parsedItems.getDependencies().get(0).getInstallFlag());
        assertEquals("i-fi-fi-qsjk-scripts", parsedItems.getDependencies().get(1).getCode());
        assertFalse(parsedItems.getDependencies().get(1).getInstallFlag());
    }

    @Test
    public void persistsUncheckedModulesAsInstallFlagFalseAndAlignsV5PomOverStaleR6DiskTemplate() throws Exception {
        // 1. Unchecking workspace modules sets installFlag = false while preserving non-workspace external items
        YprProductYamlModel.YprProductConfig cfg = new YprProductYamlModel.YprProductConfig();
        cfg.getDependencies().add(new YprProductYamlModel.YprDependencyItem(
                "mod-be", "mod-be", "APPLICATION", "c", "客开产品", "udm-domain", "客开领域", "udm", "客开产品", 0, true
        ));
        cfg.getDependencies().add(new YprProductYamlModel.YprDependencyItem(
                "mod-fe", "mod-fe", "APPLICATION", "c", "客开产品", "udm-domain", "客开领域", "udm", "客开产品", 1, true
        ));
        cfg.getDependencies().add(new YprProductYamlModel.YprDependencyItem(
                "external-platform-dep", "平台依赖", "APPLICATION", "p", "生态产品", "", "", "", "", 2, true
        ));

        YprProductYamlModel.mergeSelectedModulesIntoDependencies(
                cfg,
                List.of("mod-be"),
                List.of("mod-be", "mod-fe")
        );

        YprProductYamlModel.YprDependencyItem beDep = cfg.getDependencies().stream()
                .filter(d -> d.getCode().equals("mod-be")).findFirst().orElseThrow();
        YprProductYamlModel.YprDependencyItem feDep = cfg.getDependencies().stream()
                .filter(d -> d.getCode().equals("mod-fe")).findFirst().orElseThrow();
        YprProductYamlModel.YprDependencyItem extDep = cfg.getDependencies().stream()
                .filter(d -> d.getCode().equals("external-platform-dep")).findFirst().orElseThrow();
        assertTrue(beDep.getInstallFlag());
        assertFalse("Unchecked workspace module must be persisted with installFlag=false", feDep.getInstallFlag());
        assertTrue("External non-workspace dependency must retain its installFlag", extDep.getInstallFlag());

        // 2. V5 project with stale scaffold `disk/application.properties` (V3 / R6_2407) auto-aligns to V5 (c.5.0.2507)
        Path v5Ws = tempFolder.newFolder("qsjk_bipv5_scaffold").toPath();
        Files.createDirectories(v5Ws.resolve("i-fi-fi-qsjk-be"));
        Files.writeString(
                v5Ws.resolve("i-fi-fi-qsjk-be/pom.xml"),
                """
                <project>
                  <parent>
                    <groupId>com.yonyou.iuap</groupId>
                    <artifactId>yonbip-eco-parent</artifactId>
                    <version>5.0.0.0-RELEASE</version>
                  </parent>
                  <properties>
                    <yms.version>25.7.0-RELEASE</yms.version>
                  </properties>
                </project>
                """,
                StandardCharsets.UTF_8
        );
        Files.createDirectories(v5Ws.resolve("disk"));
        Files.writeString(
                v5Ws.resolve("disk/application.properties"),
                """
                productLine=c
                productLineName=客开产品
                productCode=i-fi-fi-qsjk
                productName=i-fi-fi-qsjk
                majorVersion=V3
                version=R6_2407
                innerCode=0403062407
                """,
                StandardCharsets.UTF_8
        );

        assertEquals(
                YprProductYamlModel.YprPlatformGeneration.V5_2507,
                YprProductYamlModel.detectWorkspacePlatformGenerationFromPoms(v5Ws)
        );
        YprProductYamlModel.YprProductConfig preview = YprProductYamlModel.previewDiscConfig(v5Ws, "qsjk_bipv5", null);
        assertEquals("c.5.0.2507", preview.getShowVersion());
        assertFalse(preview.getNeedMultilang());

        Path materialized = YprProductYamlModel.ensureDiscLayout(v5Ws, "qsjk_bipv5", null);
        String renderedProps = Files.readString(materialized.resolve("application.properties"), StandardCharsets.UTF_8);
        assertTrue(renderedProps.contains("majorVersion=5"));
        assertTrue(renderedProps.contains("version=0.2507"));
        assertTrue(renderedProps.contains("innerCode=10405002507"));
    }

    @Test
    public void omitsPlaintextAccessSecretOnDiskAndPreservesUnknownYamlExtensionFields() throws Exception {
        String yamlWithExtensionsAndSecret = """
                code: c-ext-demo
                name: 扩展字段保留盘
                showVersion: c.6.0.2605
                productLineCode: c
                customRootFlag: keep-me
                customBuildMeta:
                  owner: team-fi
                  channel: canary
                ymsConfig:
                  ymsConsoleUrl: https://yms.example.com
                  ymsConsoleEnv: test
                  ymsConsoleAccessKey: ak-live
                  ymsConsoleAccessSecret: top-secret-sk-value
                  ymsConsoleTenantId: t-100
                  authenticationMethod: AKAS
                  customYmsTimeout: 90
                dependencies:
                  - code: mod-be
                    name: 后端
                    installFlag: true
                    customDepTag: core-service
                """;

        YprProductYamlModel.YprProductConfig parsed = YprProductYamlModel.fromYaml(yamlWithExtensionsAndSecret);
        assertEquals("top-secret-sk-value", parsed.getYmsConfig().getYmsConsoleAccessSecret());
        assertEquals("keep-me", parsed.getExtraFields().get("customRootFlag"));
        assertEquals(90, parsed.getYmsConfig().getExtraFields().get("customYmsTimeout"));
        assertEquals("core-service", parsed.getDependencies().get(0).getExtraFields().get("customDepTag"));

        // Default persistence to disks/<disc>/product.yaml MUST strip plaintext AccessSecret while keeping extensions
        Path discDir = tempFolder.newFolder("disc-no-secret").toPath();
        Files.createDirectories(discDir.resolve("setup"));
        Files.writeString(discDir.resolve("setup/yms.json"), "{}", StandardCharsets.UTF_8);
        YprProductYamlModel.saveDiscConfig(discDir, parsed);

        String savedYaml = Files.readString(discDir.resolve("product.yaml"), StandardCharsets.UTF_8);
        String savedProps = Files.readString(discDir.resolve("application.properties"), StandardCharsets.UTF_8);
        assertFalse("product.yaml on disk must not contain plaintext AccessSecret", savedYaml.contains("top-secret-sk-value"));
        assertFalse("application.properties on disk must not contain plaintext AccessSecret", savedProps.contains("top-secret-sk-value"));
        assertTrue(savedYaml.contains("customRootFlag: keep-me"));
        assertTrue(savedYaml.contains("owner: team-fi"));
        assertTrue(savedYaml.contains("customYmsTimeout: 90"));
        assertTrue(savedYaml.contains("customDepTag: core-service"));

        // Legacy plaintext secret scrubbing extracts (ak, sk) and rewrites file without secret
        Files.writeString(discDir.resolve("product.yaml"), yamlWithExtensionsAndSecret, StandardCharsets.UTF_8);
        kotlin.Pair<String, String> scrubbed = YprProductYamlModel.extractAndScrubPlaintextSecret(discDir);
        assertNotNull(scrubbed);
        assertEquals("ak-live", scrubbed.getFirst());
        assertEquals("top-secret-sk-value", scrubbed.getSecond());
        assertFalse(Files.readString(discDir.resolve("product.yaml"), StandardCharsets.UTF_8).contains("top-secret-sk-value"));
        assertNull("Second scrub returns null once secret is cleared", YprProductYamlModel.extractAndScrubPlaintextSecret(discDir));

        // Co-existing application.properties and product.properties with residual plaintext secrets are ALSO scrubbed
        // (even when product.yaml already has an empty secret!), and ONLY after secretPersister succeeds!
        Files.writeString(
                discDir.resolve("application.properties"),
                "# comment preserved\nyms.console.accessKey=ak-app-props\nyms.console.accessSecret=sk-in-app-props\nproductCode=c-ext-demo\n",
                StandardCharsets.UTF_8
        );
        Files.writeString(
                discDir.resolve("product.properties"),
                "ymsConsoleAccessKey=ak-legacy-props\nymsConsoleAccessSecret=sk-in-legacy-props\n",
                StandardCharsets.UTF_8
        );

        // If PasswordSafe persister fails (`false`), files MUST keep their secret rather than losing credentials
        List<kotlin.Pair<String, String>> failedAttempt = YprProductYamlModel.migrateAndScrubAllPlaintextSecrets(
                discDir,
                (ak, sk) -> false
        );
        assertTrue(failedAttempt.isEmpty());
        assertTrue(Files.readString(discDir.resolve("application.properties"), StandardCharsets.UTF_8).contains("sk-in-app-props"));
        assertTrue(Files.readString(discDir.resolve("product.properties"), StandardCharsets.UTF_8).contains("sk-in-legacy-props"));

        // When persister succeeds (`true`), both co-existing .properties files are scrubbed cleanly
        List<kotlin.Pair<String, String>> migratedPairs = YprProductYamlModel.migrateAndScrubAllPlaintextSecrets(
                discDir,
                (ak, sk) -> true
        );
        assertEquals(2, migratedPairs.size());
        assertTrue(migratedPairs.contains(new kotlin.Pair<>("ak-app-props", "sk-in-app-props")));
        assertTrue(migratedPairs.contains(new kotlin.Pair<>("ak-legacy-props", "sk-in-legacy-props")));
        String scrubbedAppProps = Files.readString(discDir.resolve("application.properties"), StandardCharsets.UTF_8);
        String scrubbedLegacyProps = Files.readString(discDir.resolve("product.properties"), StandardCharsets.UTF_8);
        assertFalse(scrubbedAppProps.contains("sk-in-app-props"));
        assertTrue(scrubbedAppProps.contains("# comment preserved"));
        assertTrue(scrubbedAppProps.contains("productCode=c-ext-demo"));
        assertFalse(scrubbedLegacyProps.contains("sk-in-legacy-props"));

        // Priority conflict: when product.yaml and legacy .properties both have secrets for the SAME AK,
        // product.yaml's current secret MUST win (never overwritten by stale .properties!), and escaped/multiline keys are scrubbed!
        Path conflictDisc = tempFolder.newFolder("disc-priority-conflict").toPath();
        Files.writeString(
                conflictDisc.resolve("product.yaml"),
                """
                code: c-prio
                name: 优先级测试
                showVersion: c.6.0.2605
                ymsConfig:
                  ymsConsoleUrl: https://yms.example.com
                  ymsConsoleAccessKey: ak-shared
                  ymsConsoleAccessSecret: sk-newest-from-yaml
                """,
                StandardCharsets.UTF_8
        );
        Files.writeString(
                conflictDisc.resolve("application.properties"),
                "yms\\.console\\.accessKey = ak-shared\nyms\\.console\\.accessSecret = sk-stale-escaped-key\n",
                StandardCharsets.UTF_8
        );
        Files.writeString(
                conflictDisc.resolve("product.properties"),
                "ymsConsoleAccessKey=ak-shared\nymsConfig.\\\n  ymsConsoleAccessSecret=sk-stale-multiline-key\n",
                StandardCharsets.UTF_8
        );

        java.util.Map<String, String> persistedMap = new java.util.LinkedHashMap<>();
        YprProductYamlModel.migrateAndScrubAllPlaintextSecrets(conflictDisc, (ak, sk) -> {
            persistedMap.put(ak, sk);
            return true;
        });
        assertEquals("product.yaml secret must not be overwritten by stale .properties!", "sk-newest-from-yaml", persistedMap.get("ak-shared"));
        java.util.Properties checkAppProps = new java.util.Properties();
        checkAppProps.load(Files.newBufferedReader(conflictDisc.resolve("application.properties"), StandardCharsets.UTF_8));
        assertEquals("", checkAppProps.getProperty("yms.console.accessSecret", ""));
        java.util.Properties checkProdProps = new java.util.Properties();
        checkProdProps.load(Files.newBufferedReader(conflictDisc.resolve("product.properties"), StandardCharsets.UTF_8));
        assertEquals("", checkProdProps.getProperty("ymsConfig.ymsConsoleAccessSecret", ""));

        // First-time disc creation from legacy root disk/application.properties migrates secret and scrubs root file
        Path rootMigrateWs = tempFolder.newFolder("ws-first-root-migrate").toPath();
        Files.createDirectories(rootMigrateWs.resolve("disk"));
        Files.writeString(
                rootMigrateWs.resolve("disk/application.properties"),
                "productCode=c-root-mig\nshowVersion=c.5.0.2507\nyms.console.accessKey=ak-root-only\nyms.console.accessSecret=sk-root-only\n",
                StandardCharsets.UTF_8
        );
        java.util.Map<String, String> rootPersisted = new java.util.LinkedHashMap<>();
        Path newDiscFromRoot = YprProductYamlModel.ensureDiscLayout(rootMigrateWs, "c-root-mig", null, (ak, sk) -> {
            rootPersisted.put(ak, sk);
            return true;
        });
        assertEquals("sk-root-only", rootPersisted.get("ak-root-only"));
        assertFalse(Files.readString(newDiscFromRoot.resolve("product.yaml"), StandardCharsets.UTF_8).contains("sk-root-only"));
        assertFalse(Files.readString(rootMigrateWs.resolve("disk/application.properties"), StandardCharsets.UTF_8).contains("sk-root-only"));

        // Disc name traversal ("..", ".", "../escape") MUST be rejected and never write product.yaml outside disks/
        assertEquals("", YprProductYamlModel.sanitizeDiscName(".."));
        assertEquals("", YprProductYamlModel.sanitizeDiscName("."));
        assertEquals("c-valid_1.0", YprProductYamlModel.sanitizeDiscName("c-valid_1.0"));
        Path traversalWs = tempFolder.newFolder("ws-disc-traversal").toPath();
        org.junit.Assert.assertThrows(
                IllegalArgumentException.class,
                () -> YprProductYamlModel.resolveSafeDiscDirectory(traversalWs, "..")
        );
        org.junit.Assert.assertThrows(
                IllegalArgumentException.class,
                () -> YprProductYamlModel.ensureDiscLayout(traversalWs, "..", null)
        );
        org.junit.Assert.assertThrows(
                IllegalArgumentException.class,
                () -> YprProductYamlModel.previewDiscConfig(traversalWs, "../outside", null)
        );
        assertFalse("product.yaml must never be created in workspace root via '..' disc name",
                Files.exists(traversalWs.resolve("product.yaml")));

        // When legacy secret exists ONLY in disks/<disc>/application.properties (no product.yaml yet)
        // and PasswordSafe persistence fails (`false`), ensureDiscLayout MUST NOT overwrite application.properties and lose the secret!
        Path failedMigWs = tempFolder.newFolder("ws-failed-app-props-mig").toPath();
        Path preExistingDisc = Files.createDirectories(failedMigWs.resolve("disks/c-only-app-props"));
        Files.writeString(
                preExistingDisc.resolve("application.properties"),
                "productCode=c-only-app-props\nshowVersion=c.5.0.2507\nyms.console.accessKey=ak-precious\nyms.console.accessSecret=sk-precious-only-copy\n",
                StandardCharsets.UTF_8
        );
        YprProductYamlModel.ensureDiscLayout(failedMigWs, "c-only-app-props", null, (ak, sk) -> false);
        assertTrue(Files.isRegularFile(preExistingDisc.resolve("product.yaml")));
        assertFalse("product.yaml still omits plaintext secret",
                Files.readString(preExistingDisc.resolve("product.yaml"), StandardCharsets.UTF_8).contains("sk-precious-only-copy"));
        assertTrue(
                "Original application.properties MUST retain its secret when PasswordSafe store fails!",
                Files.readString(preExistingDisc.resolve("application.properties"), StandardCharsets.UTF_8).contains("sk-precious-only-copy")
        );

        // Subsequent "Save Config" / "Open YAML" while PasswordSafe STILL fails MUST ALSO preserve the unmigrated secret!
        YprProductYamlModel.YprProductConfig editedCfg = YprProductYamlModel.loadDiscConfig(preExistingDisc);
        editedCfg.setDescription("updated-after-failed-migration");
        YprProductYamlModel.saveDiscConfig(preExistingDisc, editedCfg, false, (ak, sk) -> false);
        assertTrue(
                "Saving config after failed migration must NOT wipe unmigrated secret in application.properties!",
                Files.readString(preExistingDisc.resolve("application.properties"), StandardCharsets.UTF_8).contains("sk-precious-only-copy")
        );
        assertEquals("sk-precious-only-copy",
                YprProductYamlModel.findAnyUnmigratedPlaintextSecret(preExistingDisc, "ak-precious"));

        // Once PasswordSafe succeeds, saving config migrates the secret and scrubs application.properties cleanly
        java.util.Map<String, String> recoveredStore = new java.util.LinkedHashMap<>();
        YprProductYamlModel.saveDiscConfig(preExistingDisc, editedCfg, false, (ak, sk) -> {
            recoveredStore.put(ak, sk);
            return true;
        });
        assertEquals("sk-precious-only-copy", recoveredStore.get("ak-precious"));
        assertFalse(
                "Once PasswordSafe succeeds, application.properties is scrubbed cleanly",
                Files.readString(preExistingDisc.resolve("application.properties"), StandardCharsets.UTF_8).contains("sk-precious-only-copy")
        );

        // Symlink inside disks/ pointing outside disks/ MUST be excluded from listDiscNames and rejected by resolveSafeDiscDirectory
        Path symlinkWs = tempFolder.newFolder("ws-symlink-disc").toPath();
        Path externalVictim = tempFolder.newFolder("external-outside-disks").toPath();
        Files.createDirectories(symlinkWs.resolve("disks/real-disc"));
        Path symlinkDisc = symlinkWs.resolve("disks/linked-outside");
        Files.createSymbolicLink(symlinkDisc, externalVictim);

        assertEquals(List.of("real-disc"), YprProductYamlModel.listDiscNames(symlinkWs));
        org.junit.Assert.assertThrows(
                IllegalArgumentException.class,
                () -> YprProductYamlModel.resolveSafeDiscDirectory(symlinkWs, "linked-outside")
        );
        org.junit.Assert.assertThrows(
                IllegalArgumentException.class,
                () -> YprProductYamlModel.ensureDiscLayout(symlinkWs, "linked-outside", null)
        );
        assertFalse(Files.exists(externalVictim.resolve("product.yaml")));
    }
}
