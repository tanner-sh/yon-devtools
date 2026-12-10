package com.tanner.bip.deps;

import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public class BipMavenSettingsServiceTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void rendersSettingsXmlWithoutCredentialsAndStripsTrailingPath() {
        String xml = BipMavenSettingsService.renderSettingsXml(
                "https://repo.yyrd.com/artifactory/repository/",
                null,
                null
        );
        Assert.assertTrue(xml.contains("<url>https://repo.yyrd.com/artifactory/repository/</url>"));
        Assert.assertTrue(xml.contains("<url>https://repo.yyrd.com/artifactory/repository</url>"));
        Assert.assertTrue(xml.contains("<activeProfile>jfrog</activeProfile>"));
        Assert.assertFalse(xml.contains("<username>"));
        Assert.assertFalse(xml.contains("<password>"));
    }

    @Test
    public void escapesCredentialsInServerBlockWhenProvided() {
        String xml = BipMavenSettingsService.renderSettingsXml(
                "repo.internal.example.com:8443",
                "dev&admin",
                "p@ss<1>"
        );
        Assert.assertTrue(xml.contains("<url>https://repo.internal.example.com:8443/artifactory/repository/</url>"));
        Assert.assertTrue(xml.contains("<username>dev&amp;admin</username>"));
        Assert.assertTrue(xml.contains("<password>p@ss&lt;1&gt;</password>"));
    }

    @Test
    public void discoversNestedBackendRootPomInMultiProjectWorkspaceWithoutAddingChildSubmodules() throws Exception {
        Path ws = tempFolder.newFolder("qsjk_bipv5").toPath();
        // Nested backend aggregator + child module (typical YonBIP Flagship workspace layout)
        Path beRoot = Files.createDirectories(ws.resolve("i-fi-fi-qsjk-be"));
        Path beChild = Files.createDirectories(beRoot.resolve("qsjk-service"));
        Files.writeString(beRoot.resolve("pom.xml"), "<project/>", StandardCharsets.UTF_8);
        Files.writeString(beChild.resolve("pom.xml"), "<project/>", StandardCharsets.UTF_8);

        // Frontend & ignored directories
        Path feDir = Files.createDirectories(ws.resolve("i-fi-fi-qsjk-fe"));
        Files.writeString(feDir.resolve("package.json"), "{}", StandardCharsets.UTF_8);
        Path ymsHomeDir = Files.createDirectories(ws.resolve("yms-home/sub"));
        Files.writeString(ymsHomeDir.resolve("pom.xml"), "<project/>", StandardCharsets.UTF_8);

        List<Path> discovered = BipMavenSettingsService.discoverRootPomFiles(ws, 4);
        Assert.assertEquals(1, discovered.size());
        Assert.assertEquals(beRoot.resolve("pom.xml"), discovered.get(0));
    }
}
