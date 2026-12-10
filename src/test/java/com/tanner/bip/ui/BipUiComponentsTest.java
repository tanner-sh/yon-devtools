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
}
