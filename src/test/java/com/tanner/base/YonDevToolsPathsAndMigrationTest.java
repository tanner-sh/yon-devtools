package com.tanner.base;

import com.tanner.bip.config.BipProjectSettings;
import org.jdom.Element;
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
import static org.junit.Assert.assertTrue;

public class YonDevToolsPathsAndMigrationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void ensuresProjectWorkDirWithWildcardGitignoreIdempotently() throws Exception {
        Path ws = tempFolder.newFolder("ws").toPath();
        Path workDir = YonDevToolsPaths.ensureProjectWorkDir(ws);
        assertEquals(ws.resolve(".yon-devtools"), workDir);

        Path gitignore = workDir.resolve(".gitignore");
        assertTrue(Files.isRegularFile(gitignore));
        String content = Files.readString(gitignore, StandardCharsets.UTF_8);
        assertTrue(content.contains("*"));

        // Custom user edit to .gitignore is preserved on subsequent calls
        Files.writeString(gitignore, "*\n!keep.txt\n", StandardCharsets.UTF_8);
        YonDevToolsPaths.ensureProjectWorkDir(ws);
        assertEquals("*\n!keep.txt\n", Files.readString(gitignore, StandardCharsets.UTF_8));
    }

    @Test
    public void resolvesDefaultExportDirectoryPreferringSavedThenDesktopThenUserHome() throws Exception {
        Path fakeHome = tempFolder.newFolder("user-home").toPath();
        // When Desktop does not exist yet, falls back to user home
        assertEquals(
                fakeHome.toAbsolutePath().normalize(),
                YonDevToolsPaths.resolveDefaultExportDir(null, null, fakeHome.toString())
        );

        // When Desktop exists, defaults to ~/Desktop
        Path desktop = Files.createDirectories(fakeHome.resolve("Desktop"));
        assertEquals(
                desktop.toAbsolutePath().normalize(),
                YonDevToolsPaths.resolveDefaultExportDir("", null, fakeHome.toString())
        );

        // When a valid saved directory exists, prefers saved directory
        Path savedDir = Files.createDirectories(fakeHome.resolve("custom-exports"));
        assertEquals(
                savedDir.toAbsolutePath().normalize(),
                YonDevToolsPaths.resolveDefaultExportDir(savedDir.toString(), null, fakeHome.toString())
        );

        // File resolution defaults to ~/Desktop/<fileName>
        assertEquals(
                desktop.resolve("preset-query-result.json").toAbsolutePath().normalize(),
                YonDevToolsPaths.resolveDefaultExportFile(null, "preset-query-result.json", fakeHome.toString())
        );
    }

    @Test
    public void migratesLegacyUapEnvSettingXmlAndDeletesObsoleteFile() throws Exception {
        Path ideaDir = tempFolder.newFolder(".idea").toPath();
        Path legacyUapXml = ideaDir.resolve("uapEnvSetting.xml");
        Files.writeString(
                legacyUapXml,
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <project version="4">
                  <component name="NccEnvSetting"
                             uapHomePath="/opt/nchome"
                             uapVersion="ncc2105"
                             ex_modules="gl,arap"
                             must_modules="uapbd"
                             connectd_data_source="design"
                             lastPatcherPath="/tmp/patches"
                             developer="tanner" />
                </project>
                """,
                StandardCharsets.UTF_8
        );

        UapProjectEnvironment env = new UapProjectEnvironment();
        assertTrue(env.migrateFromIdeaDir(ideaDir));
        assertTrue(
                "Legacy uapEnvSetting.xml must be retained until yon-devtools.xml is persisted",
                Files.exists(legacyUapXml)
        );

        assertEquals("/opt/nchome", env.getUapHomePath());
        assertEquals("ncc2105", env.getUapVersion());
        assertEquals("gl,arap", env.getEx_modules());
        assertEquals("uapbd", env.getMust_modules());
        assertEquals("design", env.getConnected_data_source());
        assertEquals("/tmp/patches", env.getLastPatcherPath());
        assertEquals("tanner", env.getDeveloper());

        // New serialized state uses YonUapSettings & connectedDataSource
        Element serialized = env.getState();
        assertNotNull(serialized);
        assertEquals("YonUapSettings", serialized.getName());
        assertEquals("design", serialized.getAttributeValue("connectedDataSource"));

        // Once yon-devtools.xml is persisted with YonUapSettings, legacy XML is safely deleted
        Files.writeString(
                ideaDir.resolve("yon-devtools.xml"),
                "<project version=\"4\"><component name=\"YonUapSettings\" uapHomePath=\"/opt/nchome\"/></project>",
                StandardCharsets.UTF_8
        );
        assertTrue(env.migrateFromIdeaDir(ideaDir));
        assertFalse("Obsolete uapEnvSetting.xml must be deleted after yon-devtools.xml is persisted", Files.exists(legacyUapXml));
    }

    @Test
    public void migratesLegacyBipEnvSettingXmlAndDeletesObsoleteFile() throws Exception {
        Path ideaDir = tempFolder.newFolder(".idea-bip").toPath();
        Path legacyBipXml = ideaDir.resolve("bipEnvSetting.xml");
        Files.writeString(
                legacyBipXml,
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <project version="4">
                  <component name="YonBipEnvSetting">
                    <option name="workbenchUrl" value="https://bip.example.com" />
                    <option name="accessKey" value="ak-legacy" />
                    <option name="envCode" value="test" />
                    <option name="serverPort" value="62900" />
                    <option name="selectedModules">
                      <list>
                        <option value="yonbip-fi-voucher" />
                      </list>
                    </option>
                  </component>
                </project>
                """,
                StandardCharsets.UTF_8
        );

        BipProjectSettings settings = new BipProjectSettings();
        assertTrue(settings.migrateFromIdeaDir(ideaDir));
        assertTrue(
                "Legacy bipEnvSetting.xml must be retained until yon-devtools.xml is persisted",
                Files.exists(legacyBipXml)
        );

        BipProjectSettings.State state = settings.getState();
        assertEquals("https://bip.example.com", state.getWorkbenchUrl());
        assertEquals("ak-legacy", state.getAccessKey());
        assertEquals("test", state.getEnvCode());
        assertEquals(62900, state.getServerPort());
        assertEquals(List.of("yonbip-fi-voucher"), state.getSelectedModules());

        // Once yon-devtools.xml is persisted with YonBipSettings, legacy XML is safely deleted
        Files.writeString(
                ideaDir.resolve("yon-devtools.xml"),
                "<project version=\"4\"><component name=\"YonBipSettings\"/></project>",
                StandardCharsets.UTF_8
        );
        assertTrue(settings.migrateFromIdeaDir(ideaDir));
        assertFalse("Obsolete bipEnvSetting.xml must be deleted after yon-devtools.xml is persisted", Files.exists(legacyBipXml));
    }

    @Test
    public void keepsLegacyXmlUntouchedWhenExpectedComponentIsMissing() throws Exception {
        Path ideaDir = tempFolder.newFolder(".idea-unknown").toPath();
        Path legacyUapXml = ideaDir.resolve("uapEnvSetting.xml");
        Files.writeString(legacyUapXml, "<project version=\"4\"><component name=\"Unrelated\"/></project>", StandardCharsets.UTF_8);

        UapProjectEnvironment env = new UapProjectEnvironment();
        assertFalse(env.migrateFromIdeaDir(ideaDir));
        assertTrue(Files.exists(legacyUapXml));
    }
}
