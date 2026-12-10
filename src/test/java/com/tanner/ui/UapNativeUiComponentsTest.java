package com.tanner.ui;

import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.actionSystem.impl.SimpleDataContext;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.testFramework.TestActionEvent;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.ui.components.JBPasswordField;
import com.tanner.actionsearch.MyChooseByNameItemProvider;
import com.tanner.actionsearch.NccActionItem;
import com.tanner.devconfig.DevConfigDialog;
import com.tanner.devconfig.UapDevConfigurable;
import com.tanner.langsearch.LangSearchPanel;
import com.tanner.script.export.dlg.ScriptExportDlg;

import javax.swing.JComponent;

public class UapNativeUiComponentsTest extends BasePlatformTestCase {

    public void testDataSourcePasswordFieldUsesMaskedPasswordComponent() {
        DevConfigDialog dialog = new DevConfigDialog(getProject());
        try {
            assertTrue("Password field must use JBPasswordField rather than plain text",
                    dialog.passwordField() instanceof JBPasswordField);
        } finally {
            dialog.close(DialogWrapper.CANCEL_EXIT_CODE);
        }
    }

    public void testSettingsConfigurableLifecycleCreatesAndDisposesCleanly() {
        UapDevConfigurable configurable = new UapDevConfigurable(getProject());
        try {
            assertEquals("UAP Dev", configurable.getDisplayName());
            JComponent component = configurable.createComponent();
            assertNotNull(component);
            assertFalse(configurable.isModified());
            configurable.reset();
            assertFalse(configurable.isModified());
        } finally {
            configurable.disposeUIResources();
        }
    }

    public void testScriptExportDialogValidatesEmptyCriteriaWithoutFormFiles() {
        AnActionEvent event = TestActionEvent.createTestEvent(
                SimpleDataContext.getSimpleContext(CommonDataKeys.PROJECT, getProject()));
        ScriptExportDlg dialog = new ScriptExportDlg(event);
        try {
            assertNotNull("Empty criteria should trigger inline ValidationInfo", dialog.doValidate());
            dialog.lightNodeCodeField().setText("200201");
            assertNull("Filled node code should pass criteria validation", dialog.doValidate());
        } finally {
            dialog.close(DialogWrapper.CANCEL_EXIT_CODE);
        }
    }

    public void testIconsAndLangSearchPanelAndActionMatchingLoadCleanly() {
        assertNotNull(UapIcons.ACTION_LOGO);
        assertNotNull(UapIcons.TOOL_WINDOW);

        LangSearchPanel panel = new LangSearchPanel(getProject(), getTestRootDisposable());
        assertNotNull(panel.getResultTable());
        assertNotNull(panel.getSearchField());

        NccActionItem item = new NccActionItem("ar.bill.save", "保存应收单", "nccloud.web.ar.SaveAction");
        assertTrue(MyChooseByNameItemProvider.matches(item, "应收"));
        assertTrue(MyChooseByNameItemProvider.matches(item, "saveaction"));
        assertFalse(MyChooseByNameItemProvider.matches(item, "nonexistent"));
    }
}
