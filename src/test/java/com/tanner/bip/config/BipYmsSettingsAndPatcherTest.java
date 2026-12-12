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
}
