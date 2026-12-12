package com.tanner.ui;

import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.actionSystem.impl.SimpleDataContext;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.util.Disposer;
import com.intellij.testFramework.TestActionEvent;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.ui.components.JBPasswordField;
import com.tanner.actionsearch.MyChooseByNameItemProvider;
import com.tanner.actionsearch.NccActionItem;
import com.tanner.base.UapProjectEnvironment;
import com.tanner.base.YonProjectStackDetector;
import com.tanner.bip.config.BipProjectSettings;
import com.tanner.dbdriver.entity.DatabaseDriverInfo;
import com.tanner.dbdriver.entity.DriverInfo;
import com.tanner.devconfig.DevConfigDialog;
import com.tanner.devconfig.UapDevConfigPanel;
import com.tanner.devconfig.UapDevConfigurable;
import com.tanner.devconfig.ui.UapDataSourceComponent;
import com.tanner.devconfig.util.DataSourceUtil;
import com.tanner.langsearch.LangSearchPanel;
import com.tanner.module.action.CreateNewUapModuleAction;
import com.tanner.prop.entity.DataSourceMeta;
import com.tanner.script.export.dlg.ScriptExportDlg;
import com.intellij.openapi.actionSystem.ActionPlaces;

import javax.swing.JComponent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

public class UapNativeUiComponentsTest extends BasePlatformTestCase {

    public void testStandaloneDataSourceComponentWorksInManagerAndSelectorModesWithoutDialogWrapper() {
        UapDataSourceComponent selector = new UapDataSourceComponent(
                getProject(),
                UapDataSourceComponent.Mode.SELECTOR,
                () -> getProject().getBasePath()
        );
        try {
            assertTrue(selector.passwordField() instanceof JBPasswordField);
            assertFalse(selector.getRequirePropXmlFile());
            selector.markDataSourcesLoaded(getProject().getBasePath(), null);

            DriverInfo mysqlDriver = new DriverInfo();
            mysqlDriver.setDriverType("MySQL8");
            mysqlDriver.setDriverClass("com.mysql.cj.jdbc.Driver");
            mysqlDriver.setDriverUrl("jdbc:mysql://localhost:3306/ncc");
            DatabaseDriverInfo dbType = new DatabaseDriverInfo();
            dbType.setDatabaseType("MYSQL");
            dbType.setDatabase(new DriverInfo[]{mysqlDriver});

            DataSourceUtil.fillCombo(selector.databaseTypeBox(), new DatabaseDriverInfo[]{dbType}, selector);
            selector.databaseTypeBox().setSelectedItem("MYSQL");
            selector.driverBox().setSelectedItem("MySQL8");
            assertEquals("3306", selector.portField().getText());
        } finally {
            Disposer.dispose(selector);
        }

        UapDataSourceComponent manager = new UapDataSourceComponent(
                getProject(),
                UapDataSourceComponent.Mode.MANAGER,
                () -> getProject().getBasePath()
        );
        try {
            assertTrue(manager.getRequirePropXmlFile());
            assertNotNull(manager.getComponent());
        } finally {
            Disposer.dispose(manager);
        }
    }

    public void testStandaloneUapDevConfigPanelAndSettingsConfigurableAreDecoupledFromDialog() {
        UapDevConfigPanel standalonePanel = new UapDevConfigPanel(getProject(), true);
        try {
            assertNotNull(standalonePanel.getComponent());
            assertTrue(standalonePanel.getDataSourceComponent().passwordField() instanceof JBPasswordField);
        } finally {
            Disposer.dispose(standalonePanel);
        }

        YonDevToolsOverviewConfigurable overview = new YonDevToolsOverviewConfigurable(getProject());
        try {
            assertEquals("Yon DevTools", overview.getDisplayName());
            assertNotNull(overview.createComponent());
            assertFalse(overview.isModified());
        } finally {
            overview.disposeUIResources();
        }

        UapDevConfigurable configurable = new UapDevConfigurable(getProject());
        try {
            assertEquals("UAP / NCC", configurable.getDisplayName());
            JComponent component = configurable.createComponent();
            assertNotNull(component);
            assertFalse(configurable.isModified());
            configurable.reset();
            assertFalse(configurable.isModified());
        } finally {
            configurable.disposeUIResources();
        }
    }

    public void testEnvironmentWidgetAndProjectActions() {
        var manager = com.intellij.openapi.actionSystem.ActionManager.getInstance();
        assertNotNull(manager.getAction("dev.health"));
        assertNotNull(manager.getAction("dev.sync.project"));
        var widget = new EnvironmentWidgetFactory().createWidget(getProject());
        try {
            assertEquals("YonDevTools.Environment", widget.ID());
            assertNotNull(widget.getComponent());
        } finally {
            widget.dispose();
        }
    }

    public void testUiChoicesAreScopedAndClearedWithBlankValues() {
        UiPrefs a = new UiPrefs(getProject(), "test.a");
        UiPrefs b = new UiPrefs(getProject(), "test.b");
        a.set("filter", true);
        assertTrue(a.flag("filter", false));
        assertFalse(b.flag("filter", false));
        a.set("filter", "");
        assertEquals("", a.get("filter"));
    }

    public void testSharedCheckableTablePanelTracksBulkCheckChanges() {
        BulkTableModel model = new BulkTableModel(
                new String[]{"序号", "选中", "名称"},
                new Class<?>[]{Integer.class, Boolean.class, String.class},
                Set.of(1)
        );
        CheckableTablePanel tablePanel = new CheckableTablePanel(
                model, 1, "空", new int[]{50, 50, 200}, List.of(), List.of()
        );
        AtomicInteger lastChecked = new AtomicInteger(-1);
        tablePanel.addCheckStateListener((checked, total) -> {
            lastChecked.set(checked);
            return kotlin.Unit.INSTANCE;
        });

        tablePanel.replaceRows(List.of(
                new Object[]{1, true, "uapbd"},
                new Object[]{2, false, "arap"}
        ));
        assertEquals(2, tablePanel.totalCount());
        assertEquals(1, tablePanel.countChecked());
        assertEquals(1, lastChecked.get());

        tablePanel.setAllChecked(true);
        assertEquals(2, tablePanel.countChecked());
        assertEquals(2, lastChecked.get());

        tablePanel.setAllChecked(false);
        assertEquals(0, tablePanel.countChecked());
        assertEquals(0, lastChecked.get());
    }

    public void testThinDevConfigDialogAndScriptExportDialogPreserveBehavior() {
        DevConfigDialog devDialog = new DevConfigDialog(getProject());
        try {
            assertTrue(devDialog.passwordField() instanceof JBPasswordField);
        } finally {
            devDialog.close(DialogWrapper.CANCEL_EXIT_CODE);
        }

        AnActionEvent event = TestActionEvent.createTestEvent(
                SimpleDataContext.getSimpleContext(CommonDataKeys.PROJECT, getProject()));
        ScriptExportDlg scriptDialog = new ScriptExportDlg(event);
        try {
            assertNotNull("Empty criteria should trigger inline ValidationInfo", scriptDialog.doValidate());
            scriptDialog.lightNodeCodeField().setText("200201");
            assertNull("Filled node code should pass criteria validation", scriptDialog.doValidate());
        } finally {
            scriptDialog.close(DialogWrapper.CANCEL_EXIT_CODE);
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

    public void testManagerModeIsStrictlyReadOnlyPopulatesOverviewTableAndNeverWritesPropXml() throws Exception {
        Path tempHome = Files.createTempDirectory("uap-ds-readonly-test");
        Path binDir = Files.createDirectories(tempHome.resolve("ierp/bin"));
        byte[] originalPropBytes = "<root><dataSource><dataSourceName>nc65</dataSourceName></dataSource></root>"
                .getBytes(StandardCharsets.UTF_8);
        Path propFile = binDir.resolve("prop.xml");
        Files.write(propFile, originalPropBytes);

        UapProjectEnvironment environment = UapProjectEnvironment.getInstance(getProject());
        String previousHome = environment.getUapHomePath();
        environment.setUapHomePath("");

        UapDevConfigPanel panel = new UapDevConfigPanel(getProject(), true);
        try {
            environment.setUapHomePath(tempHome.toString());
            panel.homeField().setText(tempHome.toString());
            UapDataSourceComponent ds = panel.getDataSourceComponent();

            assertFalse("Detail host field must be read-only in MANAGER mode", ds.hostField().isEditable());
            assertNotNull("SysConfig launcher button must be present", ds.getSysConfigBtn());

            DriverInfo mysqlDriver = new DriverInfo();
            mysqlDriver.setDriverType("MySQL8");
            mysqlDriver.setDriverClass("com.mysql.cj.jdbc.Driver");
            mysqlDriver.setDriverUrl("jdbc:mysql://127.0.0.1:3306/ncc");
            DatabaseDriverInfo dbType = new DatabaseDriverInfo();
            dbType.setDatabaseType("MYSQL");
            dbType.setDatabase(new DriverInfo[]{mysqlDriver});
            DataSourceUtil.fillCombo(ds.databaseTypeBox(), new DatabaseDriverInfo[]{dbType}, ds);

            DataSourceMeta prodMeta = new DataSourceMeta();
            prodMeta.setDataSourceName("nc65");
            prodMeta.setDatabaseType("MYSQL");
            prodMeta.setDriverClassName("com.mysql.cj.jdbc.Driver");
            prodMeta.setDatabaseUrl("jdbc:mysql://127.0.0.1:3306/nc65");
            prodMeta.setUser("root");
            prodMeta.setPassword("secret");
            DataSourceUtil.fillCombo(ds.databaseBox(), new DataSourceMeta[]{prodMeta}, ds);
            ds.markDataSourcesLoaded(tempHome.toString(), originalPropBytes);

            assertEquals(1, ds.getOverviewTableModel().getRowCount());
            assertEquals("nc65", ds.getOverviewTableModel().getValueAt(0, 0));

            // Selecting/inspecting a datasource or saving NC Home must never mark dirty or touch prop.xml
            ds.databaseBox().setSelectedIndex(-1);
            ds.databaseBox().setSelectedIndex(0);
            assertFalse("Inspecting an existing datasource should not mark panel dirty", panel.isModified());

            panel.setLibSynced(true);
            assertEquals(UapDevConfigPanel.SaveOutcome.SAVED, panel.saveAll());
            org.junit.Assert.assertArrayEquals(
                    "prop.xml on disk must remain strictly untouched (all writes delegated to SysConfig)",
                    originalPropBytes,
                    Files.readAllBytes(propFile)
            );
        } finally {
            Disposer.dispose(panel);
            environment.setUapHomePath(previousHome);
            com.intellij.openapi.util.io.FileUtil.delete(tempHome.toFile());
        }
    }

    public void testAsyncFallbackPasswordRememberBindsToCapturedDataSourceEvenAfterSelectionSwitches() throws Exception {
        Path tempHome = Files.createTempDirectory("uap-ds-async-pwd-test");
        UapDataSourceComponent selector = new UapDataSourceComponent(
                getProject(),
                UapDataSourceComponent.Mode.SELECTOR,
                tempHome::toString
        );
        try {
            selector.markDataSourcesLoaded(tempHome.toString(), null);
            DriverInfo mysqlDriver = new DriverInfo();
            mysqlDriver.setDriverType("MySQL8");
            mysqlDriver.setDriverClass("com.mysql.cj.jdbc.Driver");
            mysqlDriver.setDriverUrl("jdbc:mysql://127.0.0.1:3306/ncc");
            DatabaseDriverInfo dbType = new DatabaseDriverInfo();
            dbType.setDatabaseType("MYSQL");
            dbType.setDatabase(new DriverInfo[]{mysqlDriver});
            DataSourceUtil.fillCombo(selector.databaseTypeBox(), new DatabaseDriverInfo[]{dbType}, selector);

            DataSourceMeta dsA = new DataSourceMeta();
            dsA.setDataSourceName("ds_alpha");
            dsA.setDatabaseType("MYSQL");
            dsA.setDriverClassName("com.mysql.cj.jdbc.Driver");
            dsA.setDatabaseUrl("jdbc:mysql://127.0.0.1:3306/alpha");
            dsA.setUser("user_a");
            dsA.setPassword("");
            dsA.setPasswordDecoded(false);

            DataSourceMeta dsB = new DataSourceMeta();
            dsB.setDataSourceName("ds_beta");
            dsB.setDatabaseType("MYSQL");
            dsB.setDriverClassName("com.mysql.cj.jdbc.Driver");
            dsB.setDatabaseUrl("jdbc:mysql://127.0.0.1:3306/beta");
            dsB.setUser("user_b");
            dsB.setPassword("");
            dsB.setPasswordDecoded(false);

            selector.setDataSourceLoading(true);
            selector.restoreSelection("ds_beta");
            DataSourceUtil.fillCombo(selector.databaseBox(), new DataSourceMeta[]{dsA, dsB}, selector);
            selector.markDataSourcesLoaded(tempHome.toString(), null);
            assertEquals("ds_beta", selector.getCurrMeta().getDataSourceName());
            selector.restoreSelection("ds_missing");
            assertEquals("ds_beta", selector.getCurrMeta().getDataSourceName());
            selector.databaseBox().setSelectedItem("ds_alpha");
            selector.passwordField().setText("secret-for-alpha");

            // Capture ConnectionSettings while ds_alpha is selected, then switch UI to ds_beta before async callback fires
            DataSourceUtil.ConnectionSettings capturedForAlpha = selector.currentConnectionSettings();
            selector.databaseBox().setSelectedItem("ds_beta");
            assertEquals("ds_beta", selector.getCurrMeta().getDataSourceName());

            selector.rememberPasswordIfFallback(capturedForAlpha);

            assertEquals(
                    "Password must be saved under ds_alpha (captured at task start), not current currMeta",
                    "secret-for-alpha",
                    com.tanner.devconfig.util.UapDataSourceCredentialStore.getSavedPassword(
                            getProject(), tempHome.toString(), "ds_alpha")
            );
            assertEquals(
                    "ds_beta password slot must remain untouched",
                    "",
                    com.tanner.devconfig.util.UapDataSourceCredentialStore.getSavedPassword(
                            getProject(), tempHome.toString(), "ds_beta")
            );
        } finally {
            com.tanner.devconfig.util.UapDataSourceCredentialStore.setSavedPassword(
                    getProject(), tempHome.toString(), "ds_alpha", null);
            com.tanner.devconfig.util.UapDataSourceCredentialStore.setSavedPassword(
                    getProject(), tempHome.toString(), "ds_beta", null);
            Disposer.dispose(selector);
            com.intellij.openapi.util.io.FileUtil.delete(tempHome.toFile());
        }
    }

    public void testClearingNcHomePersistsEmptyPathInsteadOfFakeSave() throws Exception {
        UapProjectEnvironment environment = UapProjectEnvironment.getInstance(getProject());
        String previousHome = environment.getUapHomePath();
        String previousVersion = environment.getUapVersion();
        environment.setUapHomePath("/tmp/previously-configured-nchome");
        environment.setUapVersion("ncc2105");

        UapDevConfigPanel panel = new UapDevConfigPanel(getProject(), true);
        try {
            assertEquals("/tmp/previously-configured-nchome", panel.homeField().getText());
            panel.homeField().setText("");
            assertTrue("Clearing a configured NC Home must mark panel modified", panel.isModified());

            assertEquals(UapDevConfigPanel.SaveOutcome.CLEARED_HOME, panel.saveAll());
            assertEquals("", environment.getUapHomePath());
            assertEquals("", environment.getUapVersion());
            assertFalse(panel.isModified());

            // Saving again when already blank is a true no-op
            assertEquals(UapDevConfigPanel.SaveOutcome.NO_OP, panel.saveAll());
        } finally {
            Disposer.dispose(panel);
            environment.setUapHomePath(previousHome);
            environment.setUapVersion(previousVersion);
        }
    }

    public void testStackDetectorAndPopupVisibilityIsolatePureFlagshipVsClassicUap() {
        UapProjectEnvironment uapEnv = UapProjectEnvironment.getInstance(getProject());
        BipProjectSettings bipSettings = BipProjectSettings.getInstance(getProject());
        String prevNcHome = uapEnv.getUapHomePath();
        String prevWb = bipSettings.getState().getWorkbenchUrl();

        try {
            // 1. Pure YonBIP Flagship project: Bip popup visible, popup New UAP Module hidden
            uapEnv.setUapHomePath("");
            bipSettings.getState().setWorkbenchUrl("https://bip.example.com");
            YonProjectStackDetector.invalidateCache(getProject());

            assertEquals(
                    YonProjectStackDetector.ProjectStack.YONBIP_FLAGSHIP,
                    YonProjectStackDetector.detectStack(getProject())
            );

            BipProjectPopupActionGroup bipPopup = new BipProjectPopupActionGroup();
            AnActionEvent popupEvent = AnActionEvent.createFromAnAction(
                    bipPopup,
                    null,
                    ActionPlaces.PROJECT_VIEW_POPUP,
                    SimpleDataContext.getProjectContext(getProject())
            );
            bipPopup.update(popupEvent);
            assertTrue(popupEvent.getPresentation().isEnabledAndVisible());

            CreateNewUapModuleAction newUapModuleAction = new CreateNewUapModuleAction();
            AnActionEvent newMenuPopupEvent = AnActionEvent.createFromAnAction(
                    newUapModuleAction,
                    null,
                    ActionPlaces.PROJECT_VIEW_POPUP,
                    SimpleDataContext.getProjectContext(getProject())
            );
            newUapModuleAction.update(newMenuPopupEvent);
            assertFalse(
                    "Popup New menu must hide 'New UAP Module' inside a pure YonBIP Flagship project",
                    newMenuPopupEvent.getPresentation().isVisible()
            );

            // 2. Classic UAP project (NC Home configured, no YonBIP workbench): Bip popup hidden, New UAP Module visible
            uapEnv.setUapHomePath("/opt/nchome");
            bipSettings.getState().setWorkbenchUrl("");
            YonProjectStackDetector.invalidateCache(getProject());

            assertEquals(
                    YonProjectStackDetector.ProjectStack.UAP_CLASSIC,
                    YonProjectStackDetector.detectStack(getProject())
            );

            bipPopup.update(popupEvent);
            assertFalse(
                    "Project right-click menu must hide YonBIP subgroup in a pure UAP project",
                    popupEvent.getPresentation().isVisible()
            );

            newUapModuleAction.update(newMenuPopupEvent);
            assertTrue(newMenuPopupEvent.getPresentation().isVisible());
        } finally {
            uapEnv.setUapHomePath(prevNcHome);
            bipSettings.getState().setWorkbenchUrl(prevWb);
            YonProjectStackDetector.invalidateCache(getProject());
        }
    }

    public void testDataSourcePasswordRevealToggleAndCopyDecryptedPassword() throws Exception {
        UapDataSourceComponent dsComponent = new UapDataSourceComponent(
                getProject(),
                UapDataSourceComponent.Mode.MANAGER
        );
        try {
            dsComponent.getPwdText().setText("decrypted-secret-2026");
            assertFalse("Manager mode password field must remain read-only", dsComponent.getPwdText().isEditable());
            assertTrue("Manager mode password field must remain selectable/enabled", dsComponent.getPwdText().isEnabled());
            assertTrue("Password must be masked by default", dsComponent.getPwdText().getEchoChar() != 0);

            // Toggle reveal -> echoChar becomes 0 (plaintext visible)
            dsComponent.getTogglePwdBtn().doClick();
            assertEquals("Echo char must be 0 when password is revealed", 0, dsComponent.getPwdText().getEchoChar());

            // Copy button puts decrypted password into clipboard
            dsComponent.getCopyPwdBtn().doClick();
            String copied = com.intellij.openapi.ide.CopyPasteManager.getInstance()
                    .getContents(java.awt.datatransfer.DataFlavor.stringFlavor);
            assertEquals("decrypted-secret-2026", copied);

            // Toggle hide or begin new load -> masks password again
            dsComponent.beginDataSourceLoad();
            assertTrue("New datasource load must automatically re-mask password", dsComponent.getPwdText().getEchoChar() != 0);
            assertFalse(dsComponent.getTogglePwdBtn().isSelected());
        } finally {
            dsComponent.dispose();
        }
    }

    public void testOpenHomeButtonInConfigPanelAndClassicMenuLayout() throws Exception {
        UapProjectEnvironment env = UapProjectEnvironment.getInstance(getProject());
        assertNotNull(env);
        String prevHome = env.getUapHomePath();
        Path tempHome = Files.createTempDirectory("uap-open-home-btn-");
        Path regularFile = Files.createTempFile("uap-open-home-file-", ".txt");
        UapDevConfigPanel panel = null;
        try {
            env.setUapHomePath("");
            panel = new UapDevConfigPanel(getProject(), true);
            java.util.List<java.io.File> openedDirs = new java.util.ArrayList<>();
            panel.setDirectoryOpenerForTest(openedDirs::add);

            assertFalse("Open NC Home button must be disabled when path is blank", panel.getOpenHomeBtn().isEnabled());

            // Non-existent path enables button, clicking must not open directory
            panel.getHomeBrowseField().setText(tempHome.resolve("does-not-exist").toString());
            assertTrue(panel.getOpenHomeBtn().isEnabled());
            panel.getOpenHomeBtn().doClick();
            assertTrue("Non-existent path must not invoke directory opener", openedDirs.isEmpty());

            // Regular file must not open directory
            panel.getHomeBrowseField().setText(regularFile.toString());
            panel.getOpenHomeBtn().doClick();
            assertTrue("Regular file must not invoke directory opener", openedDirs.isEmpty());

            // Valid directory opens exactly that directory
            panel.getHomeBrowseField().setText(tempHome.toString());
            panel.getOpenHomeBtn().doClick();
            assertEquals(1, openedDirs.size());
            assertEquals(tempHome.toFile(), openedDirs.get(0));

            // Clearing text disables button again
            panel.getHomeBrowseField().setText("   ");
            assertFalse(panel.getOpenHomeBtn().isEnabled());

            // Classic menu keeps Open NC Home & Clear Client Cache, delegates SysConfig to panel while keeping action registered
            com.intellij.openapi.actionSystem.ActionManager actionManager =
                    com.intellij.openapi.actionSystem.ActionManager.getInstance();
            assertNotNull("dev.runsysconfig must remain registered for Search Everywhere",
                    actionManager.getAction("dev.runsysconfig"));
            com.intellij.openapi.actionSystem.DefaultActionGroup classicGroup =
                    (com.intellij.openapi.actionSystem.DefaultActionGroup) actionManager.getAction("dev.classic.group");
            assertNotNull(classicGroup);
            java.util.Set<String> childIds = new java.util.HashSet<>();
            for (com.intellij.openapi.actionSystem.AnAction child : classicGroup.getChildActionsOrStubs()) {
                String id = actionManager.getId(child);
                if (id != null) {
                    childIds.add(id);
                }
            }
            assertTrue(childIds.contains("dev.config"));
            assertTrue(childIds.contains("dev.openuaphome"));
            assertTrue(childIds.contains("dev.clearclientcache"));
            assertFalse("dev.runsysconfig should not duplicate the panel button in dev.classic.group",
                    childIds.contains("dev.runsysconfig"));
        } finally {
            if (panel != null) {
                Disposer.dispose(panel);
            }
            env.setUapHomePath(prevHome);
            Files.deleteIfExists(regularFile);
            Files.deleteIfExists(tempHome);
        }
    }
}
