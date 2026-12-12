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
}
