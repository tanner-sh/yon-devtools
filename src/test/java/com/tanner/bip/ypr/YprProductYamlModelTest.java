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

        YprProductYamlModel.applyPresetToConfig(
                config,
                YprProductYamlModel.YprPlatformGeneration.V6_2605,
                YprProductYamlModel.YprProductLinePreset.CUSTOM_DEV
        );
        assertEquals("c.6.0.2605", config.getShowVersion());
        assertTrue(config.getNeedMultilang());
        assertTrue(YprProductYamlModel.isAfter2605(config.getShowVersion()));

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
        Path ws = tempFolder.newFolder("gsik_bipv5").toPath();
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
                YprProductYamlModel.createPresetDiscConfig("c-gsik", ws.getFileName().toString());
        assertEquals("c.5.0.2507", guessed.getShowVersion());
        assertFalse(guessed.getNeedMultilang());
    }
}
