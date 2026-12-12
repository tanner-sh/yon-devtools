package com.tanner.bip.config;

import com.intellij.execution.application.ApplicationConfiguration;
import com.intellij.execution.application.ApplicationConfigurationType;
import com.intellij.execution.configurations.JavaParameters;
import com.intellij.execution.executors.DefaultRunExecutor;
import com.intellij.openapi.options.ConfigurationException;
import com.intellij.openapi.project.Project;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.tanner.bip.yms.YmsRunConfigGenerator;
import com.tanner.bip.yms.YmsSecretProgramPatcher;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

public class BipYmsSettingsAndPatcherTest extends BasePlatformTestCase {

    public void testManualYmsRunConfigKeepsExplicitCredentialsUntouched() {
        Project project = getProject();
        BipProjectSettings.State state = BipProjectSettings.getInstance(project).getState();
        String prevAk = state.getAccessKey();
        try {
            state.setAccessKey("project-default-ak");
            BipCredentialStore.setAccessSecret(project, "project-default-ak", "project-default-sk");

            ApplicationConfiguration manualCfg = new ApplicationConfiguration(
                    "My Custom YMS Runner",
                    project,
                    ApplicationConfigurationType.getInstance()
            );
            manualCfg.setMainClassName(YmsRunConfigGenerator.YMS_MAIN_CLASS);
            assertFalse(YmsRunConfigGenerator.isPluginGeneratedYmsApplicationConfig(manualCfg));

            JavaParameters params = new JavaParameters();
            params.addEnv("access.key", "manual-ak");
            params.addEnv("access.secret", "manual-secret");

            new YmsSecretProgramPatcher().patchJavaParameters(
                    DefaultRunExecutor.getRunExecutorInstance(),
                    manualCfg,
                    params
            );

            assertEquals("manual-ak", params.getEnv().get("access.key"));
            assertEquals("manual-secret", params.getEnv().get("access.secret"));
        } finally {
            BipCredentialStore.setAccessSecret(project, "project-default-ak", "");
            state.setAccessKey(prevAk);
        }
    }

    public void testImportsVsCodeEnvForNewProjectWhilePreservingExplicitlySavedDev() throws Exception {
        Project project = getProject();
        String basePath = project.getBasePath();
        assertNotNull(basePath);
        Path vscodeDir = Files.createDirectories(Paths.get(basePath, ".vscode"));
        Path settingsJson = vscodeDir.resolve("settings.json");
        Files.writeString(
                settingsJson,
                """
                {
                  "yds.workbenchUrl": "https://wb-vs.yonyoucloud.com",
                  "yds.env": "test",
                  "yds.accessKey": "vs-ak"
                }
                """,
                StandardCharsets.UTF_8
        );
        try {
            // Fresh project state (envCodeExplicitlySet = false) MUST import yds.env = test
            BipProjectSettings settings = new BipProjectSettings();
            assertTrue(settings.hydrateFromVsCodeIfMissing(project));
            assertEquals("https://wb-vs.yonyoucloud.com", settings.getState().getWorkbenchUrl());
            assertEquals("test", settings.getState().getEnvCode());
            assertTrue(settings.getState().getEnvCodeExplicitlySet());

            // Explicitly saved `dev` (e.g. via BipConfigPanel.apply or loadState) must NOT be overwritten by yds.env=test
            BipProjectSettings savedDev = new BipProjectSettings();
            BipProjectSettings.State loadedState = new BipProjectSettings.State();
            loadedState.setEnvCode("dev");
            savedDev.loadState(loadedState);
            savedDev.hydrateFromVsCodeIfMissing(project);
            assertEquals("dev", savedDev.getState().getEnvCode());
        } finally {
            Files.deleteIfExists(settingsJson);
        }
    }

    public void testApplyValidationFailureDoesNotMutateProjectStateOrClearSessionCookie() throws Exception {
        Project project = getProject();
        BipProjectSettings.State state = BipProjectSettings.getInstance(project).getState();
        state.setWorkbenchUrl("https://wb-orig.example.com");
        state.setEnvCode("dev");
        state.setEnvCodeExplicitlySet(true);
        state.setAccessKey("ak-orig");
        state.setServerBindAddressPattern("");
        BipCredentialStore.setAccessSecret(project, "ak-orig", "sk-orig");
        BipCredentialStore.setAutoSessionCookie(project, "yht_access_token=orig-cookie", "https://wb-orig.example.com");

        BipConfigPanel panel = new BipConfigPanel(project);
        try {
            panel.getWorkbenchUrlField().setText("https://wb-changed.example.com");
            panel.getEnvCodeField().setText("review");
            panel.getAccessKeyField().setText("ak-changed");
            panel.getBindPatternField().setText("[invalid-regex");

            try {
                panel.apply();
                fail("Expected ConfigurationException on invalid regex");
            } catch (ConfigurationException expected) {
                assertTrue(expected.getMessageHtml().toString().contains("正则"));
            }

            // Every single project setting, credential, and session cookie MUST remain at original values!
            assertEquals("https://wb-orig.example.com", state.getWorkbenchUrl());
            assertEquals("dev", state.getEnvCode());
            assertEquals("ak-orig", state.getAccessKey());
            assertEquals("sk-orig", BipCredentialStore.getAccessSecret(project));
            assertEquals(
                    "yht_access_token=orig-cookie",
                    BipCredentialStore.getAutoSessionCookie(project, "https://wb-orig.example.com")
            );

            // Fix regex and re-apply -> all new settings commit cleanly
            panel.getBindPatternField().setText("^192\\.168\\..*");
            panel.apply();
            assertEquals("https://wb-changed.example.com", state.getWorkbenchUrl());
            assertEquals("review", state.getEnvCode());
            assertEquals("ak-changed", state.getAccessKey());
            assertEquals("^192\\.168\\..*", state.getServerBindAddressPattern());
            assertEquals(
                    "",
                    BipCredentialStore.getAutoSessionCookie(project, "https://wb-orig.example.com")
            );
        } finally {
            panel.dispose();
            BipCredentialStore.setAutoSessionCookie(project, "");
            state.setWorkbenchUrl("");
            state.setAccessKey("");
            state.setEnvCode("dev");
            state.setServerBindAddressPattern("");
        }
    }

    public void testSwitchingAccessKeyRetainsTargetSecretAndDefaultReadRespectsBoundKey() throws Exception {
        Project project = getProject();
        BipProjectSettings.State state = BipProjectSettings.getInstance(project).getState();
        String prevAk = state.getAccessKey();
        BipConfigPanel panel = null;
        try {
            state.setAccessKey("ak-A");
            BipCredentialStore.setAccessSecret(project, "ak-A", "sk-A-secret");
            assertTrue(BipCredentialStore.setAccessSecretForKey(project, "ak-B", "sk-B-secret"));
            BipCredentialStore.setAccessSecretForKey(project, "ak-C", "");

            panel = new BipConfigPanel(project);
            assertEquals("sk-A-secret", new String(panel.getAccessSecretField().getPassword()));

            // 1. Switch AK from ak-A to ak-B without editing secret -> ak-B's existing secret MUST be retained, never overwritten by sk-A!
            panel.getAccessKeyField().setText("ak-B");
            assertEquals("sk-B-secret", new String(panel.getAccessSecretField().getPassword()));
            panel.apply();

            assertEquals("ak-B", state.getAccessKey());
            assertEquals("sk-B-secret", BipCredentialStore.getAccessSecretForKey(project, "ak-B"));
            assertEquals("sk-B-secret", BipCredentialStore.getAccessSecret(project));
            assertEquals("sk-A-secret", BipCredentialStore.getAccessSecretForKey(project, "ak-A"));

            // 2. Switch AK from ak-B to unsaved ak-C -> secret field clears, and default getAccessSecret(project) returns empty!
            panel.getAccessKeyField().setText("ak-C");
            assertEquals("", new String(panel.getAccessSecretField().getPassword()));
            panel.apply();

            assertEquals("ak-C", state.getAccessKey());
            assertEquals("", BipCredentialStore.getAccessSecretForKey(project, "ak-C"));
            assertEquals(
                    "Default getAccessSecret(project) used by YMS launch MUST NOT leak previous AK's secret",
                    "",
                    BipCredentialStore.getAccessSecret(project)
            );
            assertEquals("sk-A-secret", BipCredentialStore.getAccessSecretForKey(project, "ak-A"));
            assertEquals("sk-B-secret", BipCredentialStore.getAccessSecretForKey(project, "ak-B"));

            // 3. Switch back to ak-A -> restores ak-A's secret cleanly
            panel.getAccessKeyField().setText("ak-A");
            panel.apply();
            assertEquals("sk-A-secret", BipCredentialStore.getAccessSecret(project));
        } finally {
            if (panel != null) panel.dispose();
            BipCredentialStore.setAccessSecret(project, "", "");
            BipCredentialStore.setAccessSecretForKey(project, "ak-A", "");
            BipCredentialStore.setAccessSecretForKey(project, "ak-B", "");
            BipCredentialStore.setAccessSecretForKey(project, "ak-C", "");
            state.setAccessKey(prevAk);
        }
    }

    public void testYmsRunConfigGeneratorPreservesUserSameNamedRunConfig() {
        Project project = getProject();
        com.intellij.execution.RunManager runManager = com.intellij.execution.RunManager.getInstance(project);
        com.intellij.execution.RunnerAndConfigurationSettings userSettings = runManager.createConfiguration(
                com.tanner.bip.yms.YmsRunConfigGenerator.DEFAULT_RUN_CONFIG_NAME,
                com.intellij.execution.application.ApplicationConfigurationType.class
        );
        com.intellij.execution.application.ApplicationConfiguration userConf =
                (com.intellij.execution.application.ApplicationConfiguration) userSettings.getConfiguration();
        userConf.setMainClassName("com.mycorp.CustomAppMain");
        userConf.setWorkingDirectory("/tmp/user-custom-dir");
        runManager.addConfiguration(userSettings);
        try {
            assertFalse(com.tanner.bip.yms.YmsRunConfigGenerator.isPluginGeneratedYmsApplicationConfig(userConf));
            kotlin.Pair<com.intellij.execution.RunnerAndConfigurationSettings, String> target =
                    com.tanner.bip.yms.YmsRunConfigGenerator.resolveManagedRunConfigurationTarget(runManager);
            assertNull("Must NOT hijack user's same-named Java Application config", target.getFirst());
            assertEquals(
                    com.tanner.bip.yms.YmsRunConfigGenerator.DEFAULT_RUN_CONFIG_NAME + " (Managed)",
                    target.getSecond()
            );
            // User config remains completely untouched
            assertEquals("com.mycorp.CustomAppMain", userConf.getMainClassName());
            assertEquals("/tmp/user-custom-dir", userConf.getWorkingDirectory());
        } finally {
            runManager.removeConfiguration(userSettings);
        }
    }
}
