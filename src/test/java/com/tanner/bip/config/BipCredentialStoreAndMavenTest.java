package com.tanner.bip.config;

import com.intellij.openapi.project.Project;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.tanner.bip.deps.BipMavenSettingsService;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public class BipCredentialStoreAndMavenTest extends BasePlatformTestCase {

    public void testKeyIsolationWithoutDefaultAk() {
        Project project = getProject();
        BipProjectSettings.State state = BipProjectSettings.getInstance(project).getState();
        String prevAk = state.getAccessKey();
        try {
            state.setAccessKey("");
            BipCredentialStore.setAccessSecret(project, "", "");
            BipCredentialStore.setAccessSecretForKey(project, "ak-A", "");
            BipCredentialStore.setAccessSecretForKey(project, "ak-B", "");

            assertTrue(BipCredentialStore.setAccessSecretForKey(project, "ak-A", "sk-secret-A"));
            assertEquals("sk-secret-A", BipCredentialStore.getAccessSecretForKey(project, "ak-A"));
            assertEquals(
                    "Querying an unsaved AK when project default AK is blank must return empty, never another key's secret",
                    "",
                    BipCredentialStore.getAccessSecretForKey(project, "ak-B")
            );

            assertTrue(BipCredentialStore.setAccessSecretForKey(project, "ak-B", "sk-secret-B"));
            assertEquals("sk-secret-A", BipCredentialStore.getAccessSecretForKey(project, "ak-A"));
            assertEquals("sk-secret-B", BipCredentialStore.getAccessSecretForKey(project, "ak-B"));

            // Switching project default AK to ak-B must still keep ak-A isolated and never leak ak-B to ak-C
            state.setAccessKey("ak-B");
            BipCredentialStore.setAccessSecret(project, "ak-B", "sk-secret-B");
            assertEquals("sk-secret-A", BipCredentialStore.getAccessSecretForKey(project, "ak-A"));
            assertEquals("sk-secret-B", BipCredentialStore.getAccessSecretForKey(project, "ak-B"));
            assertEquals("", BipCredentialStore.getAccessSecretForKey(project, "ak-C"));
        } finally {
            BipCredentialStore.setAccessSecret(project, "", "");
            BipCredentialStore.setAccessSecretForKey(project, "ak-A", "");
            BipCredentialStore.setAccessSecretForKey(project, "ak-B", "");
            state.setAccessKey(prevAk);
        }
    }

    public void testRemoveMavenCredentialsScrubsManagedSettingsXmlWhilePreservingOtherServers() throws Exception {
        Project project = getProject();
        Path managed = null;
        try {
            BipCredentialStore.setMavenRepoCredentials(project, "maven-user", "secret-pass-v1");

            managed = BipMavenSettingsService.ensureManagedSettingsXml(project, true);
            String xmlV1 = Files.readString(managed, StandardCharsets.UTF_8);
            assertTrue(xmlV1.contains("<username>maven-user</username>"));
            assertTrue(xmlV1.contains("<password>secret-pass-v1</password>"));

            // Inject a user-maintained secondary <server> entry into managed settings to ensure it is preserved
            String withCustomServer = xmlV1.replace(
                    "    </servers>",
                    "        <server>\n            <id>custom-corp</id>\n            <username>corp</username>\n            <password>corp-pass</password>\n        </server>\n    </servers>"
            );
            Files.writeString(managed, withCustomServer, StandardCharsets.UTF_8);

            // Rotate password and reuse managed settings (overwrite = false)
            BipCredentialStore.setMavenRepoCredentials(project, "maven-user", "secret-pass-v2");
            BipMavenSettingsService.ensureManagedSettingsXml(project, false);
            String xmlV2 = Files.readString(managed, StandardCharsets.UTF_8);
            assertFalse(xmlV2.contains("secret-pass-v1"));
            assertTrue(xmlV2.contains("<password>secret-pass-v2</password>"));
            assertTrue(xmlV2.contains("<id>custom-corp</id>"));
            assertTrue(xmlV2.contains("<password>corp-pass</password>"));

            // Clear Maven credentials in PasswordSafe -> reusing managed settings must remove plaintext jfrog password
            BipCredentialStore.setMavenRepoCredentials(project, "", "");
            assertNull(BipCredentialStore.getMavenRepoCredentials(project));

            BipMavenSettingsService.ensureManagedSettingsXml(project, false);
            String xmlCleared = Files.readString(managed, StandardCharsets.UTF_8);
            assertFalse("Old Maven password must be removed from managed settings.xml", xmlCleared.contains("secret-pass-v2"));
            assertFalse("Old Maven username must be removed from managed settings.xml", xmlCleared.contains("<username>maven-user</username>"));
            assertTrue("Other user server entries must stay intact", xmlCleared.contains("<id>custom-corp</id>"));
            assertTrue("Other user server credentials must stay intact", xmlCleared.contains("<password>corp-pass</password>"));
        } finally {
            BipCredentialStore.setMavenRepoCredentials(project, "", "");
            if (managed != null && project.getBasePath() != null) {
                com.tanner.base.YonDevToolsPaths.deleteRecursivelyQuietly(
                        com.tanner.base.YonDevToolsPaths.projectWorkDir(java.nio.file.Paths.get(project.getBasePath()))
                );
            }
        }
    }

    public void testApplyRepositorySwitchUpdatesRepoUrlsAndCredentialsTogether() throws Exception {
        Project project = getProject();
        BipProjectSettings.State settings = BipProjectSettings.getInstance(project).getState();
        String original = settings.getMavenRepoDomain();
        settings.setMavenRepoDomain("https://old.invalid");
        Path path = BipMavenSettingsService.ensureManagedSettingsXml(project, true);
        BipConfigPanel panel = new BipConfigPanel(project);
        try {
            panel.getMavenRepoDomainField().setText("https://new.invalid");
            panel.getMavenRepoUserField().setText("demo-user");
            panel.getMavenRepoPassField().setText("demo-placeholder");
            panel.apply();

            assertEquals("https://new.invalid", settings.getMavenRepoDomain());
            BipMavenSettingsService.ensureManagedSettingsXml(project, false);
            String xml = Files.readString(path, StandardCharsets.UTF_8);
            assertTrue("Repository URL must switch to new.invalid: " + xml,
                    xml.contains("https://new.invalid/artifactory/repository/"));
            assertTrue("Plugin repository URL must switch to new.invalid: " + xml,
                    xml.contains("<url>https://new.invalid/artifactory/repository</url>"));
            assertFalse("Old repository URL must not remain: " + xml, xml.contains("old.invalid"));
            assertTrue(xml.contains("<username>demo-user</username>"));
            assertTrue(xml.contains("<password>demo-placeholder</password>"));
        } finally {
            panel.dispose();
            settings.setMavenRepoDomain(original);
            BipCredentialStore.setMavenRepoCredentials(project, "", "");
            Files.deleteIfExists(path);
            if (project.getBasePath() != null) {
                com.tanner.base.YonDevToolsPaths.deleteRecursivelyQuietly(
                        com.tanner.base.YonDevToolsPaths.projectWorkDir(java.nio.file.Paths.get(project.getBasePath()))
                );
            }
        }
    }

    public void testApplyRefusesAutoWriteOnUserDerivedManagedSettingsWithDifferentRepo() throws Exception {
        Project project = getProject();
        BipProjectSettings.State settings = BipProjectSettings.getInstance(project).getState();
        String originalDomain = settings.getMavenRepoDomain();
        Path path = BipMavenSettingsService.ensureManagedSettingsXml(project, true);
        String userDerivedXml = BipMavenSettingsService.USER_DERIVED_SETTINGS_MARKER + "\n" +
                BipMavenSettingsService.renderSettingsXml("https://corp-a.invalid", "old-u", "old-p");
        Files.writeString(path, userDerivedXml, StandardCharsets.UTF_8);
        BipConfigPanel panel = new BipConfigPanel(project);
        try {
            panel.getMavenRepoDomainField().setText("https://corp-b.invalid");
            panel.getMavenRepoUserField().setText("new-u");
            panel.getMavenRepoPassField().setText("new-p");

            org.junit.Assert.assertThrows(
                    com.intellij.openapi.options.ConfigurationException.class,
                    panel::apply
            );
            assertEquals("Failed apply must preserve previous repo domain", originalDomain, settings.getMavenRepoDomain());
            assertEquals("User-derived settings file must remain untouched", userDerivedXml, Files.readString(path, StandardCharsets.UTF_8));
        } finally {
            panel.dispose();
            settings.setMavenRepoDomain(originalDomain);
            BipCredentialStore.setMavenRepoCredentials(project, "", "");
            Files.deleteIfExists(path);
            if (project.getBasePath() != null) {
                com.tanner.base.YonDevToolsPaths.deleteRecursivelyQuietly(
                        com.tanner.base.YonDevToolsPaths.projectWorkDir(java.nio.file.Paths.get(project.getBasePath()))
                );
            }
        }
    }

    public void testClearingTargetSecretAfterSwitchingAkPersistsEmptySecret() throws Exception {
        Project project = getProject();
        BipProjectSettings.State state = BipProjectSettings.getInstance(project).getState();
        String old = state.getAccessKey();
        state.setAccessKey("review-a");
        BipCredentialStore.setAccessSecret(project, "review-a", "");
        BipCredentialStore.setAccessSecretForKey(project, "review-b", "placeholder");
        BipConfigPanel panel = new BipConfigPanel(project);
        try {
            panel.getAccessKeyField().setText("review-b");
            assertEquals("placeholder", new String(panel.getAccessSecretField().getPassword()));
            // Explicitly clear review-b's secret and Apply -> must persist empty secret!
            panel.getAccessSecretField().setText("");
            panel.apply();
            assertEquals("", BipCredentialStore.getAccessSecretForKey(project, "review-b"));

            // Switch back to review-a and then to review-b again -> stays empty
            panel.getAccessKeyField().setText("review-a");
            panel.getAccessKeyField().setText("review-b");
            assertEquals("", new String(panel.getAccessSecretField().getPassword()));
        } finally {
            panel.dispose();
            BipCredentialStore.setAccessSecret(project, "review-b", "");
            BipCredentialStore.setAccessSecret(project, "review-a", "");
            state.setAccessKey(old);
        }
    }

    public void testFailedApplyThrowsConfigurationExceptionAndLeavesStateAndCredentialsUnchanged() throws Exception {
        Project project = getProject();
        BipProjectSettings.State state = BipProjectSettings.getInstance(project).getState();
        int originalPort = state.getServerPort();
        BipCredentialStore.setMavenRepoCredentials(project, "orig-user", "orig-pass");
        Path path = BipMavenSettingsService.ensureManagedSettingsXml(project, true);
        Files.writeString(path, "<wrong/>", StandardCharsets.UTF_8);
        BipConfigPanel panel = new BipConfigPanel(project);
        try {
            panel.getServerPortField().setText("60007");
            panel.getMavenRepoUserField().setText("review-updated");
            panel.getMavenRepoPassField().setText("placeholder");

            org.junit.Assert.assertThrows(
                    com.intellij.openapi.options.ConfigurationException.class,
                    panel::apply
            );
            assertEquals("Port must remain unchanged when apply fails", originalPort, state.getServerPort());
            kotlin.Pair<String, String> creds = BipCredentialStore.getMavenRepoCredentials(project);
            assertNotNull(creds);
            assertEquals("Maven user must remain unchanged when apply fails", "orig-user", creds.getFirst());
            assertEquals("Maven pass must remain unchanged when apply fails", "orig-pass", creds.getSecond());
            assertEquals("<wrong/>", Files.readString(path, StandardCharsets.UTF_8));
        } finally {
            panel.dispose();
            state.setServerPort(originalPort);
            BipCredentialStore.setMavenRepoCredentials(project, "", "");
            Files.deleteIfExists(path);
            if (project.getBasePath() != null) {
                com.tanner.base.YonDevToolsPaths.deleteRecursivelyQuietly(
                        com.tanner.base.YonDevToolsPaths.projectWorkDir(java.nio.file.Paths.get(project.getBasePath()))
                );
            }
        }
    }
}
