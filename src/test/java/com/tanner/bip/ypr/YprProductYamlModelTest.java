package com.tanner.bip.ypr;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class YprProductYamlModelTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void roundTripsProductYamlWithYmsConfigAndDependencies() {
        YprProductYamlModel.YprProductConfig config = new YprProductYamlModel.YprProductConfig();
        config.setCode("yonbip-fi-custom");
        config.setName("财务客开产品盘");
        config.setShowVersion("c.V3.R6_2407");
        config.getYmsConfig().setYmsConsoleUrl("https://yms.yonyoucloud.com");
        config.getYmsConfig().setYmsConsoleEnv("test");
        config.getYmsConfig().setYmsConsoleTenantId("tenant-001");
        config.getDependencies().add(new YprProductYamlModel.YprDependencyItem(
                "yonbip-fi-arap", "应付扩展", "APPLICATION", "", "", "", "", "", "", 0, true
        ));

        String yamlText = YprProductYamlModel.toYaml(config);
        assertTrue(yamlText.contains("code: yonbip-fi-custom"));
        assertTrue(yamlText.contains("ymsConsoleTenantId: tenant-001"));

        YprProductYamlModel.YprProductConfig loaded = YprProductYamlModel.fromYaml(yamlText);
        assertEquals("yonbip-fi-custom", loaded.getCode());
        assertEquals("财务客开产品盘", loaded.getName());
        assertEquals("https://yms.yonyoucloud.com", loaded.getYmsConfig().getYmsConsoleUrl());
        assertEquals("test", loaded.getYmsConfig().getYmsConsoleEnv());
        assertEquals("tenant-001", loaded.getYmsConfig().getYmsConsoleTenantId());
        assertEquals(1, loaded.getDependencies().size());
        assertEquals("yonbip-fi-arap", loaded.getDependencies().get(0).getCode());
    }

    @Test
    public void initializesStandardDiscDirectoriesAndMigratesLegacyProperties() throws Exception {
        Path ws = tempFolder.newFolder("workspace").toPath();
        Path legacyDisc = Files.createDirectories(ws.resolve("disks/legacy-disc"));
        Files.writeString(
                legacyDisc.resolve("product.properties"),
                """
                product.code=legacy-bip-disc
                product.name=旧版迁移盘
                showVersion=iuap.V3.R6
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

        YprProductYamlModel.YprProductConfig migrated = YprProductYamlModel.loadDiscConfig(discDir);
        assertEquals("legacy-bip-disc", migrated.getCode());
        assertEquals("旧版迁移盘", migrated.getName());
        assertEquals("https://yms.example.com", migrated.getYmsConfig().getYmsConsoleUrl());
        assertEquals(2, migrated.getDependencies().size());
        assertEquals("mod-be-a", migrated.getDependencies().get(0).getCode());
        assertEquals("mod-fe-b", migrated.getDependencies().get(1).getCode());

        YprProductYamlModel.mergeSelectedModulesIntoDependencies(migrated, List.of("mod-be-a", "mod-new-c"));
        assertEquals(3, migrated.getDependencies().size());
        assertEquals(List.of("workspace"), List.of(ws.getFileName().toString()));
    }
}
