package com.tanner.bip.ui;

import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.tanner.bip.config.BipDevConfigurable;
import com.tanner.bip.script.ui.BipScriptDownloadDialog;
import com.tanner.bip.yms.ui.YmsLaunchDialog;
import com.tanner.bip.ypr.ui.YprDiscCenterDialog;
import com.tanner.ui.UapBackgroundTasks;

import javax.swing.JComponent;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.concurrent.atomic.AtomicReference;

public class BipUiComponentsTest extends BasePlatformTestCase {

    public void testBipSettingsConfigurableCreatesAndResetsCleanly() {
        BipDevConfigurable configurable = new BipDevConfigurable(getProject());
        try {
            assertEquals("YonBIP 旗舰版", configurable.getDisplayName());
            JComponent component = configurable.createComponent();
            assertNotNull(component);
            assertFalse(configurable.isModified());
            configurable.reset();
            assertFalse(configurable.isModified());
        } finally {
            configurable.disposeUIResources();
        }
    }

    public void testBipScriptDownloadDialogAndYprDiscCenterDialogRenderCleanly() {
        BipScriptDownloadDialog scriptDialog = new BipScriptDownloadDialog(getProject());
        try {
            // Engine tab starts blank when workspace has no yonbuilder.json -> inline validation fires
            assertNotNull(scriptDialog.doValidate());
        } finally {
            scriptDialog.close(DialogWrapper.CANCEL_EXIT_CODE);
        }

        YprDiscCenterDialog yprDialog = new YprDiscCenterDialog(getProject());
        try {
            // Default disc is auto-initialized in memory without touching disk
            assertNull(yprDialog.doValidate());
        } finally {
            yprDialog.close(DialogWrapper.CANCEL_EXIT_CODE);
        }
        if (getProject().getBasePath() != null) {
            assertFalse(
                    "Opening and cancelling YprDiscCenterDialog must not create disks/ on disk",
                    Files.exists(Paths.get(getProject().getBasePath(), "disks"))
            );
        }

        YmsLaunchDialog ymsDialog = new YmsLaunchDialog(getProject());
        try {
            assertEquals("YonBIP 旗舰版 — 本地 YMS 微服务部署与联调启动", ymsDialog.getTitle());
        } finally {
            ymsDialog.close(DialogWrapper.CANCEL_EXIT_CODE);
        }
    }

    public void testRunModalSafeDeliversCallbackOnEdt() {
        AtomicReference<String> delivered = new AtomicReference<>();
        UapBackgroundTasks.runModalSafe(
                getProject(),
                () -> false,
                null,
                null,
                () -> "scanned-ok",
                val -> {
                    delivered.set(val);
                    return kotlin.Unit.INSTANCE;
                },
                null,
                "error"
        );
        long deadline = System.currentTimeMillis() + 5000L;
        while (delivered.get() == null && System.currentTimeMillis() < deadline) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
        }
        assertEquals("scanned-ok", delivered.get());
    }

    public void testSeparatesAutoCapturedChromeSessionCookieFromManualOverrideInSettingsUi() throws Exception {
        com.tanner.bip.config.BipCredentialStore.setAutoSessionCookie(getProject(), "yht_access_token=auto_cdp_tok; tenantid=t1");
        com.tanner.bip.config.BipCredentialStore.setManualSessionCookie(getProject(), "");
        com.tanner.bip.client.BipHttpClient.INSTANCE.setCdpCookieResolver((proj, origin) -> null);

        BipDevConfigurable configurable = new BipDevConfigurable(getProject());
        try {
            configurable.createComponent();
            configurable.reset();
            // Auto-captured cookie must NOT leak into manualCookieField or get wiped when user applies settings
            configurable.apply();
            assertEquals(
                    "yht_access_token=auto_cdp_tok; tenantid=t1",
                    com.tanner.bip.config.BipCredentialStore.getAutoSessionCookie(getProject())
            );
            assertEquals(
                    "",
                    com.tanner.bip.config.BipCredentialStore.getManualSessionCookie(getProject())
            );
            assertEquals(
                    "yht_access_token=auto_cdp_tok; tenantid=t1",
                    com.tanner.bip.client.BipHttpClient.resolveCookieOrThrow(getProject(), "http://192.0.2.10")
            );

            // Manual override takes precedence over stale auto cookie when CDP Chrome is closed
            com.tanner.bip.config.BipCredentialStore.setManualSessionCookie(getProject(), "manual_tok_999");
            assertEquals(
                    "yht_access_token=manual_tok_999",
                    com.tanner.bip.client.BipHttpClient.resolveCookieOrThrow(getProject(), "http://192.0.2.10")
            );

            // Switching workbench origin must NOT leak cookies bound to the previous workbench origin
            com.tanner.bip.config.BipProjectSettings settings =
                    com.tanner.bip.config.BipProjectSettings.getInstance(getProject());
            settings.getState().setWorkbenchUrl("https://wb-old.example.com");
            com.tanner.bip.config.BipCredentialStore.setAutoSessionCookie(
                    getProject(), "yht_access_token=old_auto_tok", "https://wb-old.example.com"
            );
            com.tanner.bip.config.BipCredentialStore.setManualSessionCookie(
                    getProject(), "old_manual_tok", "https://wb-old.example.com"
            );
            assertEquals(
                    "yht_access_token=old_manual_tok",
                    com.tanner.bip.client.BipHttpClient.resolveCookieOrThrow(getProject(), "https://wb-old.example.com")
            );
            settings.getState().setWorkbenchUrl("https://wb-new.example.com");
            org.junit.Assert.assertThrows(
                    com.tanner.base.BusinessException.class,
                    () -> com.tanner.bip.client.BipHttpClient.resolveCookieOrThrow(getProject(), "https://wb-new.example.com")
            );

            // Editing ONLY workbenchUrl in BipConfigPanel without touching manualCookieField must NOT re-bind old cookie to new URL!
            settings.getState().setWorkbenchUrl("https://wb-one.example.com");
            com.tanner.bip.config.BipCredentialStore.setManualSessionCookie(
                    getProject(), "tok_bound_to_one", "https://wb-one.example.com"
            );
            com.tanner.bip.config.BipConfigPanel panel = new com.tanner.bip.config.BipConfigPanel(getProject());
            try {
                assertEquals("tok_bound_to_one", new String(panel.getManualCookieField().getPassword()));
                panel.getWorkbenchUrlField().setText("https://wb-two.example.com");
                panel.apply();
                assertEquals(
                        "Unmodified manual cookie field must clear instead of re-binding to wb-two",
                        "",
                        new String(panel.getManualCookieField().getPassword())
                );
                org.junit.Assert.assertThrows(
                        com.tanner.base.BusinessException.class,
                        () -> com.tanner.bip.client.BipHttpClient.resolveCookieOrThrow(getProject(), "https://wb-two.example.com")
                );
                assertEquals(
                        "Original binding to wb-one remains intact",
                        "tok_bound_to_one",
                        com.tanner.bip.config.BipCredentialStore.getManualSessionCookie(getProject(), "https://wb-one.example.com")
                );

                // Even if user edits manualCookieField on wb-one and undoes back to tok_bound_to_one BEFORE changing URL to wb-three,
                // switching URL must clear the field and never bind wb-one's cookie to wb-three!
                settings.getState().setWorkbenchUrl("https://wb-one.example.com");
                panel.reset();
                assertEquals("tok_bound_to_one", new String(panel.getManualCookieField().getPassword()));
                panel.getManualCookieField().setText("tok_bound_to_one_edited");
                panel.getManualCookieField().setText("tok_bound_to_one");
                panel.getWorkbenchUrlField().setText("https://wb-three.example.com");
                assertEquals(
                        "Changing workbench URL must immediately clear manual cookie typed under previous URL",
                        "",
                        new String(panel.getManualCookieField().getPassword())
                );
                panel.apply();
                org.junit.Assert.assertThrows(
                        com.tanner.base.BusinessException.class,
                        () -> com.tanner.bip.client.BipHttpClient.resolveCookieOrThrow(getProject(), "https://wb-three.example.com")
                );
            } finally {
                panel.dispose();
            }

            // UapBackgroundTasks.run onFinally executes cleanup even when disposed check skips onSuccess!
            java.util.concurrent.atomic.AtomicBoolean finallyCalled = new java.util.concurrent.atomic.AtomicBoolean(false);
            java.util.concurrent.atomic.AtomicBoolean successCalled = new java.util.concurrent.atomic.AtomicBoolean(false);
            UapBackgroundTasks.run(
                    getProject(),
                    "disposed-cleanup-test",
                    true,
                    () -> true, // simulate disposed/unavailable UI before onSuccess!
                    null,
                    null,
                    indicator -> "work-done",
                    val -> {
                        successCalled.set(true);
                        return kotlin.Unit.INSTANCE;
                    },
                    null,
                    null,
                    "err",
                    () -> {
                        finallyCalled.set(true);
                        return kotlin.Unit.INSTANCE;
                    }
            );
            long cleanupDeadline = System.currentTimeMillis() + 5000L;
            while (!finallyCalled.get() && System.currentTimeMillis() < cleanupDeadline) {
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
            }
            assertTrue("onFinally must always fire to release locks & staging directories", finallyCalled.get());
            assertFalse("onSuccess must be skipped when disposed", successCalled.get());

            // Key-scoped AK/SK storage keeps per-disc distinct AK/SK pairs isolated from project default AK/SK
            settings.getState().setAccessKey("ak-project-default");
            com.tanner.bip.config.BipCredentialStore.setAccessSecret(getProject(), "ak-project-default", "sk-project-default");
            assertTrue(com.tanner.bip.config.BipCredentialStore.setAccessSecretForKey(getProject(), "ak-disc-independent", "sk-disc-independent"));
            assertEquals("sk-project-default", com.tanner.bip.config.BipCredentialStore.getAccessSecretForKey(getProject(), "ak-project-default"));
            assertEquals("sk-disc-independent", com.tanner.bip.config.BipCredentialStore.getAccessSecretForKey(getProject(), "ak-disc-independent"));
            assertEquals("", com.tanner.bip.config.BipCredentialStore.getAccessSecretForKey(getProject(), "ak-unknown-other"));
            settings.getState().setAccessKey("");
            settings.getState().setWorkbenchUrl("");
        } finally {
            com.tanner.bip.config.BipCredentialStore.setAutoSessionCookie(getProject(), "");
            com.tanner.bip.config.BipCredentialStore.setManualSessionCookie(getProject(), "");
            com.tanner.bip.client.BipHttpClient.INSTANCE.setCdpCookieResolver(
                    com.tanner.bip.yms.ChromeCdpLauncher::extractCookiesForOrigin
            );
            configurable.disposeUIResources();
        }
    }
}
