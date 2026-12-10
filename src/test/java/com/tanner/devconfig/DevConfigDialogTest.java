package com.tanner.devconfig;

import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.tanner.base.BusinessException;
import com.tanner.base.UapProjectEnvironment;
import com.tanner.dbdriver.entity.DatabaseDriverInfo;
import com.tanner.dbdriver.entity.DriverInfo;
import com.tanner.devconfig.util.DataSourceUtil;
import com.tanner.prop.entity.DataSourceMeta;

public class DevConfigDialogTest extends BasePlatformTestCase {

    public void testHomeChangeAndFailedLoadInvalidateTheSaveState() throws Exception {
        UapProjectEnvironment environment = UapProjectEnvironment.getInstance(getProject());
        String previousHome = environment.getUapHomePath();
        environment.setUapHomePath("");
        DevConfigDialog dialog = new DevConfigDialog(getProject());
        try {
            String firstHome = getProject().getBasePath();
            dialog.homeField().setText(firstHome);
            dialog.markDataSourcesLoaded(firstHome, new byte[]{1});
            DataSourceUtil.ensureDataSourceLoaded(dialog);

            dialog.homeField().setText(firstHome + "/new");
            org.junit.Assert.assertThrows(BusinessException.class,
                    () -> DataSourceUtil.saveDesignDataSourceMeta(dialog));
            dialog.homeField().setText(firstHome);
            org.junit.Assert.assertThrows(BusinessException.class,
                    () -> DataSourceUtil.saveDesignDataSourceMeta(dialog));

            dialog.markDataSourcesLoaded(firstHome, new byte[]{1});
            dialog.beginDataSourceLoad();
            dialog.setDataSourceLoading(false);
            org.junit.Assert.assertThrows(BusinessException.class,
                    () -> DataSourceUtil.saveDesignDataSourceMeta(dialog));
        } finally {
            dialog.close(DialogWrapper.CANCEL_EXIT_CODE);
            environment.setUapHomePath(previousHome);
        }
    }

    public void testMissingDriverIsNotReplacedWithTheFirstKnownDriver() throws Exception {
        DevConfigDialog dialog = new DevConfigDialog(getProject());
        try {
            String home = getProject().getBasePath();
            dialog.homeField().setText(home);
            dialog.markDataSourcesLoaded(home, null);
            DriverInfo known = new DriverInfo();
            known.setDriverType("known");
            known.setDriverClass("test.KnownDriver");
            known.setDriverUrl("jdbc:mysql://localhost:3306/example");
            DatabaseDriverInfo type = new DatabaseDriverInfo();
            type.setDatabaseType("MYSQL");
            type.setDatabase(new DriverInfo[]{known});
            DataSourceUtil.fillCombo(dialog.databaseTypeBox(), new DatabaseDriverInfo[]{type}, dialog);
            DataSourceMeta original = new DataSourceMeta();
            original.setDatabaseType("MYSQL");
            original.setDriverClassName("test.DriverFromAnotherNcVersion");
            dialog.setCurrMeta(original);

            DataSourceUtil.fillDataSourceMeta(dialog);
            assertNull(dialog.driverBox().getSelectedItem());
            org.junit.Assert.assertThrows(BusinessException.class,
                    () -> DataSourceUtil.getConnectionSettings(dialog));
        } finally {
            dialog.close(DialogWrapper.CANCEL_EXIT_CODE);
        }
    }
}
