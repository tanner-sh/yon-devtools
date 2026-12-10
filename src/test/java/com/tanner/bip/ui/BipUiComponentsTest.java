package com.tanner.bip.ui;

import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.tanner.bip.config.BipDevConfigurable;
import com.tanner.bip.script.ui.BipScriptDownloadDialog;
import com.tanner.bip.ypr.ui.YprDiscCenterDialog;

import javax.swing.JComponent;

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
            // Default disc is auto-initialized with non-empty code and name
            assertNull(yprDialog.doValidate());
        } finally {
            yprDialog.close(DialogWrapper.CANCEL_EXIT_CODE);
        }
    }
}
