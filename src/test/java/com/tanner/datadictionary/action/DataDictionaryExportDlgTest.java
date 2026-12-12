package com.tanner.datadictionary.action;

import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.tanner.base.BusinessException;
import com.tanner.base.UapProjectEnvironment;
import com.tanner.dbdriver.entity.DriverInfo;
import com.tanner.devconfig.util.DataSourceUtil;

import java.util.List;

public class DataDictionaryExportDlgTest extends BasePlatformTestCase {

    public void testConnectionChangeInvalidatesTableListAndRejectsLateResults() throws Exception {
        UapProjectEnvironment environment = UapProjectEnvironment.getInstance(getProject());
        String previousHome = environment.getUapHomePath();
        environment.setUapHomePath("");
        DataDictionaryExportDlg dialog = new DataDictionaryExportDlg(getProject());
        try {
            assertFalse(dialog.exportPathField().getText().isBlank());
            String home = getProject().getBasePath();
            environment.setUapHomePath(home);
            dialog.markDataSourcesLoaded(home, null);
            DriverInfo driver = new DriverInfo();
            driver.setDriverType("MySQL");
            driver.setDriverClass("test.Driver");
            driver.setDriverUrl("jdbc:mysql://localhost:3306/example");
            DataSourceUtil.fillCombo(dialog.driverBox(), new DriverInfo[]{driver}, dialog);
            dialog.hostField().setText("localhost");
            dialog.databaseNameField().setText("database_a");
            var sourceA = DataSourceUtil.getConnectionSettings(dialog);
            List<Object[]> rows = List.<Object[]>of(new Object[]{1, true, "orders", "A"});
            dialog.showLoadedTables(sourceA, rows);
            assertEquals(sourceA, dialog.connectionForExport());
            assertEquals(1, dialog.table().getRowCount());

            dialog.databaseNameField().setText("database_b");
            dialog.showLoadedTables(sourceA, rows);
            assertEquals(0, dialog.table().getRowCount());
            org.junit.Assert.assertThrows(BusinessException.class, dialog::connectionForExport);

            var sourceB = DataSourceUtil.getConnectionSettings(dialog);
            dialog.showLoadedTables(sourceB, rows);
            assertEquals(sourceB, dialog.connectionForExport());
            var all = List.of(new Object[]{1, true, "orders", "订单"}, new Object[]{2, true, "items", "物料"});
            dialog.showLoadedTables(sourceB, all);
            dialog.filterLoaded("物料", false);
            assertEquals(1, dialog.table().getRowCount());
            dialog.changeVisible(false);
            dialog.filterLoaded("", true);
            assertEquals("items", dialog.table().getValueAt(0, 2));
            dialog.showLoadedTables(sourceB, all);
            assertEquals(1, dialog.table().getRowCount());
            dialog.changeVisible(true);
            assertEquals(0, dialog.table().getRowCount());
        } finally {
            dialog.close(DialogWrapper.CANCEL_EXIT_CODE);
            environment.setUapHomePath(previousHome);
        }
    }
}
