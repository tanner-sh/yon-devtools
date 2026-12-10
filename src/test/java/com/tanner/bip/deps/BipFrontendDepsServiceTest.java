package com.tanner.bip.deps;

import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public class BipFrontendDepsServiceTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void mergesRegistryLinePreservingOtherNpmrcEntries() {
        String existing = "# project npmrc\nlegacy-peer-deps=true\nregistry = https://old.example.com/npm/\nalways-auth=false\n";
        String merged = BipFrontendDepsService.mergeRegistryLine(
                existing,
                "https://repo.yyrd.com/artifactory/api/npm/ynpm-all/"
        );
        Assert.assertTrue(merged.contains("# project npmrc"));
        Assert.assertTrue(merged.contains("legacy-peer-deps=true"));
        Assert.assertTrue(merged.contains("registry=https://repo.yyrd.com/artifactory/api/npm/ynpm-all/"));
        Assert.assertFalse(merged.contains("old.example.com"));
        Assert.assertTrue(merged.contains("always-auth=false"));
    }

    @Test
    public void scansMdfAndTneProjectsWhileIgnoringExcludedFolders() throws Exception {
        Path root = temp.getRoot().toPath();

        Path mdfDir = Files.createDirectories(root.resolve("demo-fe"));
        Files.writeString(
                mdfDir.resolve("package.json"),
                "{\"name\":\"demo-fe\",\"domainKey\":\"yonbip-fi-demo\",\"scripts\":{\"dev\":\"webpack\",\"build\":\"node build.js\"}}",
                StandardCharsets.UTF_8
        );
        Files.writeString(mdfDir.resolve("build.js"), "// mdf build", StandardCharsets.UTF_8);

        Path tneDir = Files.createDirectories(root.resolve("demo-tne"));
        Files.createDirectories(tneDir.resolve("apps"));
        Files.writeString(
                tneDir.resolve("package.json"),
                "{\"name\":\"demo-tne\",\"scripts\":{\"start\":\"vite\"}}",
                StandardCharsets.UTF_8
        );

        Path ignoredNodeMod = Files.createDirectories(mdfDir.resolve("node_modules/some-pkg"));
        Files.writeString(ignoredNodeMod.resolve("package.json"), "{\"name\":\"some-pkg\"}", StandardCharsets.UTF_8);

        Path ignoredDisks = Files.createDirectories(root.resolve("disks/disc1"));
        Files.writeString(ignoredDisks.resolve("package.json"), "{\"name\":\"ignored-disc\"}", StandardCharsets.UTF_8);

        List<BipFrontendProjectScanner.FeProjectInfo> scanned = BipFrontendProjectScanner.scanWorkspace(root, 4);
        Assert.assertEquals(2, scanned.size());

        BipFrontendProjectScanner.FeProjectInfo mdf = scanned.stream()
                .filter(p -> p.getName().equals("demo-fe"))
                .findFirst()
                .orElseThrow();
        Assert.assertEquals(BipFrontendProjectScanner.FeFramework.MDF, mdf.getFramework());
        Assert.assertEquals("yonbip-fi-demo", mdf.getDomainKey());

        BipFrontendProjectScanner.FeProjectInfo tne = scanned.stream()
                .filter(p -> p.getName().equals("demo-tne"))
                .findFirst()
                .orElseThrow();
        Assert.assertEquals(BipFrontendProjectScanner.FeFramework.TNE, tne.getFramework());
    }
}
