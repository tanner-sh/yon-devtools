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

    public void testHomeChangeInvalidatesLoadedDataSourceState() throws Exception {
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
                    () -> DataSourceUtil.ensureDataSourceLoaded(dialog));

            dialog.markDataSourcesLoaded(firstHome, new byte[]{1});
            dialog.beginDataSourceLoad();
            dialog.setDataSourceLoading(false);
            org.junit.Assert.assertThrows(BusinessException.class,
                    () -> DataSourceUtil.ensureDataSourceLoaded(dialog));
        } finally {
            dialog.close(DialogWrapper.CANCEL_EXIT_CODE);
            environment.setUapHomePath(previousHome);
        }
    }

    public void testMissingDriverIsNotReplacedWithTheFirstKnownDriver() {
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

    public void testDataSourceRefreshDoesNotClearModuleSelectionDirtyFlag() throws Exception {
        UapProjectEnvironment environment = UapProjectEnvironment.getInstance(getProject());
        String previousHome = environment.getUapHomePath();
        java.nio.file.Path homeDir = java.nio.file.Files.createTempDirectory("uap-dirty-home");
        environment.setUapHomePath(homeDir.toString());
        UapDevConfigPanel panel = new UapDevConfigPanel(getProject(), true);
        try {
            panel.getSelTablePanel().replaceRows(
                    java.util.List.<Object[]>of(new Object[]{"1", Boolean.FALSE, "uapbd"})
            );
            panel.getSelTablePanel().getModel().setValueAt(Boolean.TRUE, 0, 1);
            assertTrue("Toggling module checkbox must mark panel modified", panel.isModified());

            // Simulate an async data source reload completing while Home path stays unchanged
            panel.getDataSourceComponent().beginDataSourceLoad();
            panel.getDataSourceComponent().setDataSourceLoading(false);

            assertTrue(
                    "Completing data source refresh must NOT clear module selection dirty flag",
                    panel.isModified()
            );
        } finally {
            panel.dispose();
            environment.setUapHomePath(previousHome);
            com.intellij.openapi.util.io.FileUtil.delete(homeDir.toFile());
        }
    }

    public void testManualClasspathSyncBeforeSavingHomeStillUpdatesManagedRunConfigurations() throws Exception {
        UapProjectEnvironment environment = UapProjectEnvironment.getInstance(getProject());
        String previousHome = environment.getUapHomePath();
        java.nio.file.Path homeA = java.nio.file.Files.createTempDirectory("uap-home-A");
        java.nio.file.Path homeB = java.nio.file.Files.createTempDirectory("uap-home-B");
        com.intellij.execution.RunManager runManager = com.intellij.execution.RunManager.getInstance(getProject());
        com.intellij.execution.RunnerAndConfigurationSettings runnerSettings = runManager.createConfiguration(
                "UAP-Server-Switch-Test",
                com.intellij.execution.application.ApplicationConfigurationType.class
        );
        try {
            environment.setUapHomePath(homeA.toString());
            com.intellij.execution.application.ApplicationConfiguration appConf =
                    (com.intellij.execution.application.ApplicationConfiguration) runnerSettings.getConfiguration();
            appConf.setMainClassName("ufmiddle.start.tomcat.StartDirectServer");
            appConf.setModule(getModule());
            appConf.setWorkingDirectory(homeA.toString());
            appConf.setVMParameters("-Dnc.server.location=" + homeA);
            runManager.addConfiguration(runnerSettings);

            UapDevConfigPanel panel = new UapDevConfigPanel(getProject(), true);
            try {
                panel.getHomeBrowseField().setText(homeB.toString());
                // Simulate user clicking "同步类路径" manually BEFORE clicking Save/Apply
                panel.setLibSynced(true);

                // 1. Without ierp/bin/prop.xml in homeB, update fails and rolls back project Home to homeA
                org.junit.Assert.assertThrows(BusinessException.class, panel::saveAll);
                assertEquals("Failed Home switch must roll back to homeA", homeA.toString(), environment.getUapHomePath());
                assertEquals(homeA.toString(), appConf.getWorkingDirectory());

                // 2. With valid ierp/bin/prop.xml in homeB, re-sync manually and saveAll updates managed Run Configuration
                java.nio.file.Path propXml = homeB.resolve("ierp/bin/prop.xml");
                java.nio.file.Files.createDirectories(propXml.getParent());
                java.nio.file.Files.writeString(propXml, "<root/>", java.nio.charset.StandardCharsets.UTF_8);
                panel.setLibSynced(true);
                panel.saveAll();

                assertEquals(homeB.toString(), environment.getUapHomePath());
                assertEquals(
                        "Managed UAP run configuration workingDirectory must update to homeB even when isLibSynced=true",
                        homeB.toString(),
                        appConf.getWorkingDirectory()
                );
                assertTrue(
                        "Managed UAP run configuration nc.server.location must update to homeB: " + appConf.getVMParameters(),
                        appConf.getVMParameters() != null && appConf.getVMParameters().contains(homeB.toString())
                );
            } finally {
                panel.dispose();
            }
        } finally {
            runManager.removeConfiguration(runnerSettings);
            environment.setUapHomePath(previousHome);
            com.intellij.openapi.util.io.FileUtil.delete(homeA.toFile());
            com.intellij.openapi.util.io.FileUtil.delete(homeB.toFile());
        }
    }

    public void testRollbackRestoresActualProjectLibrariesAfterManualSyncToInvalidHomeB() throws Exception {
        UapProjectEnvironment environment = UapProjectEnvironment.getInstance(getProject());
        String previousHome = environment.getUapHomePath();
        java.nio.file.Path homeA = java.nio.file.Files.createTempDirectory("uap-lib-rollback-A");
        java.nio.file.Path homeB = java.nio.file.Files.createTempDirectory("uap-lib-rollback-B");
        com.intellij.execution.RunManager runManager = com.intellij.execution.RunManager.getInstance(getProject());
        com.intellij.execution.RunnerAndConfigurationSettings runnerSettings = runManager.createConfiguration(
                "UAP-Lib-Rollback-Test",
                com.intellij.execution.application.ApplicationConfigurationType.class
        );
        try {
            java.nio.file.Files.createDirectories(homeA.resolve("external/classes"));
            java.nio.file.Files.createDirectories(homeA.resolve("ierp/bin"));
            java.nio.file.Files.writeString(homeA.resolve("ierp/bin/prop.xml"), "<root/>", java.nio.charset.StandardCharsets.UTF_8);

            // Home B has external/classes so setLibraries succeeds, but lacks ierp/bin/prop.xml so saveAll fails!
            java.nio.file.Files.createDirectories(homeB.resolve("external/classes"));

            environment.setUapHomePath(homeA.toString());
            com.tanner.library.action.LibrariesUtil.setLibraries(getProject(), homeA.toString());

            com.intellij.execution.application.ApplicationConfiguration appConf =
                    (com.intellij.execution.application.ApplicationConfiguration) runnerSettings.getConfiguration();
            appConf.setMainClassName("ufmiddle.start.tomcat.StartDirectServer");
            appConf.setModule(getModule());
            appConf.setWorkingDirectory(homeA.toString());
            runManager.addConfiguration(runnerSettings);

            UapDevConfigPanel panel = new UapDevConfigPanel(getProject(), true);
            try {
                panel.getHomeBrowseField().setText(homeB.toString());
                // Trigger real manual library sync button for Home B
                panel.getSetLibBtn().doClick();
                assertTrue(panel.isLibSynced());

                // Save fails because Home B lacks ierp/bin/prop.xml
                org.junit.Assert.assertThrows(BusinessException.class, panel::saveAll);

                // Home, Run Configuration, AND actual Project Libraries MUST all be rolled back to Home A!
                assertEquals(homeA.toString(), environment.getUapHomePath());
                assertEquals(homeA.toString(), appConf.getWorkingDirectory());

                com.intellij.openapi.roots.libraries.Library prodLib =
                        com.intellij.openapi.roots.libraries.LibraryTablesRegistrar.getInstance()
                                .getLibraryTable(getProject())
                                .getLibraryByName(com.tanner.base.ClassPathConstantUtil.PATH_NAME_PRODUCT);
                assertNotNull(prodLib);
                String joinedUrls = String.join(";", prodLib.getUrls(com.intellij.openapi.roots.OrderRootType.CLASSES));
                assertTrue("Product library must point back to Home A: " + joinedUrls, joinedUrls.contains(homeA.toString()));
                assertFalse("Product library must NOT keep Home B after failed save rollback: " + joinedUrls, joinedUrls.contains(homeB.toString()));
            } finally {
                panel.dispose();
            }
        } finally {
            runManager.removeConfiguration(runnerSettings);
            environment.setUapHomePath(previousHome);
            com.intellij.openapi.util.io.FileUtil.delete(homeA.toFile());
            com.intellij.openapi.util.io.FileUtil.delete(homeB.toFile());
        }
    }
}
