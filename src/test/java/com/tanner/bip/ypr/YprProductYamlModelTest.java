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
    public void initializesDiscLayoutAndStandardXml() throws Exception {
        Path ws = tempFolder.newFolder("demo_bipv5").toPath();

        Path discDir = YprProductYamlModel.ensureDiscLayout(ws, "c-demo-disc", null);
        assertTrue(Files.isDirectory(discDir.resolve("package")));
        assertTrue(Files.isDirectory(discDir.resolve("scripts")));
        assertTrue(Files.isDirectory(discDir.resolve("products")));
        assertTrue(Files.isDirectory(discDir.resolve("output")));
        assertTrue(Files.isRegularFile(discDir.resolve("product.yaml")));

        Path standardXml = discDir.resolve("setup/deploy/standard.xml");
        assertTrue(Files.isRegularFile(standardXml));
        String xmlInitial = Files.readString(standardXml, StandardCharsets.UTF_8);
        assertTrue(xmlInitial.contains("<module name=\"c-demo-disc\""));

        // Incremental append preserves existing modules and adds new module
        YprProductYamlModel.ensureStandardDeploymentXml(discDir, List.of("mod-be-a", "mod-be-new"));
        String xmlAfter = Files.readString(standardXml, StandardCharsets.UTF_8);
        assertTrue(xmlAfter.contains("c-demo-disc"));
        assertTrue(xmlAfter.contains("mod-be-a"));
        assertTrue(xmlAfter.contains("mod-be-new"));

        // Default guess from workspace name containing 'bipv5' chooses V5 (5.0.2507)
        YprProductYamlModel.YprProductConfig guessed =
                YprProductYamlModel.createPresetDiscConfig("c-demo", ws.getFileName().toString());
        assertEquals("c.5.0.2507", guessed.getShowVersion());
        assertFalse(guessed.getNeedMultilang());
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

        // 2. V5 project detects V5_2507 from workspace POM and initializes product.yaml with c.5.0.2507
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

        assertEquals(
                YprProductYamlModel.YprPlatformGeneration.V5_2507,
                YprProductYamlModel.detectWorkspacePlatformGenerationFromPoms(v5Ws)
        );
        YprProductYamlModel.YprProductConfig preview = YprProductYamlModel.previewDiscConfig(v5Ws, "qsjk_bipv5", null);
        assertEquals("c.5.0.2507", preview.getShowVersion());
        assertFalse(preview.getNeedMultilang());

        Path materialized = YprProductYamlModel.ensureDiscLayout(v5Ws, "qsjk_bipv5", null);
        assertTrue(Files.isRegularFile(materialized.resolve("product.yaml")));
        assertFalse("Pure v2 disc layout should not write legacy application.properties",
                Files.exists(materialized.resolve("application.properties")));
        assertEquals("c.5.0.2507", YprProductYamlModel.loadDiscConfig(materialized).getShowVersion());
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
        assertFalse("product.yaml on disk must not contain plaintext AccessSecret", savedYaml.contains("top-secret-sk-value"));
        assertFalse("Pure v2 saveDiscConfig must not emit legacy application.properties", Files.exists(discDir.resolve("application.properties")));
        assertTrue(savedYaml.contains("customRootFlag: keep-me"));
        assertTrue(savedYaml.contains("owner: team-fi"));
        assertTrue(savedYaml.contains("customYmsTimeout: 90"));
        assertTrue(savedYaml.contains("customDepTag: core-service"));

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

    @Test
    public void malformedStandardXmlThrowsBusinessExceptionAndPreservesOriginalFile() throws Exception {
        Path discDir = tempFolder.newFolder("malformed-standard-xml-disc").toPath();
        Path xmlPath = discDir.resolve(YprProductYamlModel.STANDARD_DEPLOY_XML_REL);
        Files.createDirectories(xmlPath.getParent());
        String brokenXml = "<deployments><deployment><module name=\"a\"></deployments>";
        Files.writeString(xmlPath, brokenXml, StandardCharsets.UTF_8);

        try {
            YprProductYamlModel.ensureStandardDeploymentXml(discDir, List.of("mod-a", "mod-b"), "c.5.0.2507");
            org.junit.Assert.fail("Expected BusinessException when existing standard.xml cannot be parsed");
        } catch (com.tanner.base.BusinessException expected) {
            assertTrue(expected.getMessage().contains("standard.xml"));
        }
        assertEquals("Original broken standard.xml must remain untouched", brokenXml, Files.readString(xmlPath, StandardCharsets.UTF_8));
    }

    @Test
    public void canSafelyClearPlaintextSecretRequiresMatchingAccountCredential() {
        // Account B in product.yaml must NOT be cleared just because Account A has a saved active secret
        assertFalse(com.tanner.bip.ypr.ui.YprDiscCenterDialog.canSafelyClearPlaintextSecret(
                new kotlin.Pair<>("ak-account-B", "secret-B"),
                "",
                "secret-A"
        ));
        // Account B in product.yaml CAN be cleared when Account B itself has a saved secret
        assertTrue(com.tanner.bip.ypr.ui.YprDiscCenterDialog.canSafelyClearPlaintextSecret(
                new kotlin.Pair<>("ak-account-B", "secret-B"),
                "secret-B",
                ""
        ));
        // Blank AK in product.yaml must NOT be cleared if active secret differs
        assertFalse(com.tanner.bip.ypr.ui.YprDiscCenterDialog.canSafelyClearPlaintextSecret(
                new kotlin.Pair<>("", "secret-B"),
                "",
                "secret-A"
        ));
        // Blank AK in product.yaml CAN be cleared only when active secret matches exact file secret
        assertTrue(com.tanner.bip.ypr.ui.YprDiscCenterDialog.canSafelyClearPlaintextSecret(
                new kotlin.Pair<>("", "secret-B"),
                "",
                "secret-B"
        ));
    }
}
