package com.tanner.devconfig;

import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.tanner.base.BusinessException;
import com.tanner.base.UapProjectEnvironment;
import com.tanner.devconfig.util.DataSourceUtil;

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
}
