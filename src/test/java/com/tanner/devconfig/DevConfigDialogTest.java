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

                // Home, Run Configuration, lastSyncedHomePath, AND actual Project Libraries MUST all be rolled back to Home A!
                assertEquals(homeA.toString(), environment.getUapHomePath());
                assertEquals(homeA.toString(), appConf.getWorkingDirectory());
                assertEquals(
                        "lastSyncedHomePath must roll back to Home A after failed save",
                        homeA.toString(),
                        environment.getLastSyncedHomePath()
                );

                com.intellij.openapi.roots.libraries.Library prodLib =
                        com.intellij.openapi.roots.libraries.LibraryTablesRegistrar.getInstance()
                                .getLibraryTable(getProject())
                                .getLibraryByName(com.tanner.base.ClassPathConstantUtil.PATH_NAME_PRODUCT);
                assertNotNull(prodLib);
                String joinedUrls = String.join(";", prodLib.getUrls(com.intellij.openapi.roots.OrderRootType.CLASSES));
                assertTrue("Product library must point back to Home A: " + joinedUrls, joinedUrls.contains(homeA.toString()));
                assertFalse("Product library must NOT keep Home B after failed save rollback: " + joinedUrls, joinedUrls.contains(homeB.toString()));

                // Immediately launching Home A must pass consistency check with zero errors
                String launchErr = com.tanner.debug.util.UapRunConfigurationExtension.checkLaunchConsistency(
                        environment.getUapHomePath(),
                        environment.getActiveWebApp(),
                        true,
                        appConf.getWorkingDirectory(),
                        appConf.getVMParameters(),
                        appConf.getMainClassName(),
                        com.tanner.library.action.LibrariesUtil.collectProjectUapLibraryRootPaths(getProject()),
                        environment.getLastSyncedHomePath(),
                        environment.getLastSyncedWebApp(),
                        environment.getLastSyncedZeroMutationMode(),
                        java.util.Collections.emptyList()
                );
                assertNull("Launching Home A directly after rollback should pass: " + launchErr, launchErr);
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

    public void testCancelAndResetPreserveJarDirectoryAndExpandedJarFiles() throws Exception {
        UapProjectEnvironment env = UapProjectEnvironment.getInstance(getProject());
        String previous = env.getUapHomePath();
        java.nio.file.Path homeA = java.nio.file.Files.createTempDirectory("review-jar-dir-a");
        java.nio.file.Path homeB = java.nio.file.Files.createTempDirectory("review-jar-dir-b");
        try {
            java.nio.file.Path libPath = java.nio.file.Files.createDirectories(homeA.resolve("external/lib"));
            try (java.util.jar.JarOutputStream jar = new java.util.jar.JarOutputStream(
                    java.nio.file.Files.newOutputStream(libPath.resolve("test.jar")))) {
                jar.putNextEntry(new java.util.jar.JarEntry("test.txt"));
                jar.write(1);
                jar.closeEntry();
            }
            java.nio.file.Files.createDirectories(homeB.resolve("external/classes"));
            com.intellij.openapi.vfs.VirtualFile vf =
                    com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(libPath);
            assertNotNull(vf);
            vf.refresh(false, true);

            env.setUapHomePath(homeA.toString());
            com.tanner.library.action.LibrariesUtil.setLibraries(getProject(), homeA.toString());

            com.intellij.openapi.roots.libraries.Library lib =
                    com.intellij.openapi.roots.libraries.LibraryTablesRegistrar.getInstance()
                            .getLibraryTable(getProject())
                            .getLibraryByName(com.tanner.base.ClassPathConstantUtil.PATH_NAME_PRODUCT);
            assertNotNull(lib);
            com.intellij.openapi.roots.OrderRootType type = com.intellij.openapi.roots.OrderRootType.CLASSES;
            String url = lib.getUrls(type)[0];
            assertTrue("Before cancel, external/lib must be a JAR directory", lib.isJarDirectory(url, type));
            assertTrue("Before cancel, getFiles must expand test.jar",
                    java.util.Arrays.stream(lib.getFiles(type)).anyMatch(f -> f.getUrl().contains("test.jar!/")));

            // 1. Cancel (dispose without save)
            UapDevConfigPanel panel = new UapDevConfigPanel(getProject(), true);
            try {
                panel.getHomeBrowseField().setText(homeB.toString());
                panel.getSetLibBtn().doClick();
                assertTrue(panel.isLibSynced());
            } finally {
                panel.dispose();
            }
            assertEquals(homeA.toString(), env.getLastSyncedHomePath());
            assertEquals(url, lib.getUrls(type)[0]);
            assertTrue("After cancel, external/lib must remain a JAR directory", lib.isJarDirectory(url, type));
            assertTrue("After cancel, getFiles must still expand test.jar",
                    java.util.Arrays.stream(lib.getFiles(type)).anyMatch(f -> f.getUrl().contains("test.jar!/")));

            // 2. Reset after manual sync
            UapDevConfigPanel panel2 = new UapDevConfigPanel(getProject(), true);
            try {
                panel2.getHomeBrowseField().setText(homeB.toString());
                panel2.getSetLibBtn().doClick();
                panel2.reset();
                assertTrue("After reset, external/lib must remain a JAR directory", lib.isJarDirectory(url, type));
                assertTrue("After reset, getFiles must still expand test.jar",
                        java.util.Arrays.stream(lib.getFiles(type)).anyMatch(f -> f.getUrl().contains("test.jar!/")));
            } finally {
                panel2.dispose();
            }
        } finally {
            env.setUapHomePath(previous);
            com.intellij.openapi.util.io.FileUtil.delete(homeA.toFile());
            com.intellij.openapi.util.io.FileUtil.delete(homeB.toFile());
        }
    }

    public void testAtomicRunConfigRollbackWhenServerThenClientFailsOnSpringBootHome() throws Exception {
        UapProjectEnvironment env = UapProjectEnvironment.getInstance(getProject());
        java.nio.file.Path homeA = java.nio.file.Files.createTempDirectory("review-atomic-original");
        java.nio.file.Path homeB = java.nio.file.Files.createTempDirectory("review-atomic-boot");
        com.intellij.execution.RunManager mgr = com.intellij.execution.RunManager.getInstance(getProject());
        com.intellij.execution.RunnerAndConfigurationSettings server =
                mgr.createConfiguration("A-server", com.intellij.execution.application.ApplicationConfigurationType.class);
        com.intellij.execution.RunnerAndConfigurationSettings client =
                mgr.createConfiguration("B-client", com.intellij.execution.application.ApplicationConfigurationType.class);
        com.intellij.execution.application.ApplicationConfiguration serverConf =
                (com.intellij.execution.application.ApplicationConfiguration) server.getConfiguration();
        com.intellij.execution.application.ApplicationConfiguration clientConf =
                (com.intellij.execution.application.ApplicationConfiguration) client.getConfiguration();
        String previous = env.getUapHomePath();
        try {
            env.setUapHomePath(homeA.toString());
            java.nio.file.Files.createFile(
                    java.nio.file.Files.createDirectories(homeB.resolve("WEB-INF/classes/nccloud"))
                            .resolve("FBIPApplication.class"));
            serverConf.setModule(getModule());
            serverConf.setWorkingDirectory(homeA.toString());
            serverConf.setMainClassName("ufmiddle.start.tomcat.StartDirectServer");
            serverConf.setVMParameters("-Dnc.server.location=" + homeA);
            clientConf.setModule(getModule());
            clientConf.setWorkingDirectory(homeA.toString());
            clientConf.setMainClassName("nc.starter.test.JStarter");
            mgr.addConfiguration(server);
            mgr.addConfiguration(client);

            UapDevConfigPanel panel = new UapDevConfigPanel(getProject(), true);
            try {
                panel.getHomeBrowseField().setText(homeB.toString());
                panel.getSetLibBtn().doClick();
                BusinessException ex = org.junit.Assert.assertThrows(BusinessException.class, panel::saveAll);
                assertTrue("Error should explain Spring Boot client incompatibility: " + ex.getMessage(),
                        ex.getMessage() != null && ex.getMessage().contains("Spring Boot"));
                assertEquals(homeA.toString(), env.getUapHomePath());
                assertEquals(homeA.toString(), clientConf.getWorkingDirectory());
                assertEquals(homeA.toString(), serverConf.getWorkingDirectory());
                assertEquals("ufmiddle.start.tomcat.StartDirectServer", serverConf.getMainClassName());
            } finally {
                panel.dispose();
            }
        } finally {
            mgr.removeConfiguration(server);
            mgr.removeConfiguration(client);
            env.setUapHomePath(previous);
            com.intellij.openapi.util.io.FileUtil.delete(homeA.toFile());
            com.intellij.openapi.util.io.FileUtil.delete(homeB.toFile());
        }
    }

    public void testSingleDigitVersionReturnsUnknownWithoutBreakingHomeSave() throws Exception {
        java.nio.file.Path root = java.nio.file.Files.createTempDirectory("review-single-ver");
        try {
            java.nio.file.Path ini = root.resolve("ncscript/uap/setup.ini");
            java.nio.file.Files.createDirectories(ini.getParent());
            java.nio.file.Files.writeString(ini, "version=8\n", java.nio.charset.StandardCharsets.UTF_8);
            assertEquals("unknown", com.tanner.base.UapUtil.getUapVersion(root.toString()));
        } finally {
            com.intellij.openapi.util.io.FileUtil.delete(root.toFile());
        }
    }

    public void testClearHomeAfterManualSyncDoesNotRestoreStaleSyncedMarkersOnDispose() throws Exception {
        UapProjectEnvironment env = UapProjectEnvironment.getInstance(getProject());
        String previousHome = env.getUapHomePath();
        String previousSyncedHome = env.getLastSyncedHomePath();
        String previousSyncedApp = env.getLastSyncedWebApp();
        String previousSyncedMode = env.getLastSyncedZeroMutationMode();
        java.nio.file.Path homeA = java.nio.file.Files.createTempDirectory("uap-clear-home-A");
        java.nio.file.Path homeB = java.nio.file.Files.createTempDirectory("uap-clear-home-B");
        try {
            java.nio.file.Files.createDirectories(homeA.resolve("external/classes"));
            java.nio.file.Files.createDirectories(homeB.resolve("external/classes"));

            env.setUapHomePath(homeA.toString());
            com.tanner.library.action.LibrariesUtil.setLibraries(getProject(), homeA.toString());
            assertEquals(homeA.toString(), env.getLastSyncedHomePath());

            UapDevConfigPanel panel = new UapDevConfigPanel(getProject(), true);
            try {
                // Switch to Home B and click manual sync (sets manualSyncedUnsavedChange = true)
                panel.getHomeBrowseField().setText(homeB.toString());
                panel.getSetLibBtn().doClick();
                assertTrue(panel.isLibSynced());

                // Then clear Home and save
                panel.getHomeBrowseField().setText("");
                assertEquals(UapDevConfigPanel.SaveOutcome.CLEARED_HOME, panel.saveAll());
                assertEquals("", env.getUapHomePath());
                assertEquals("", env.getLastSyncedHomePath());
            } finally {
                // Closing Settings / Dialog calls dispose() -> must NOT restore Home A's stale lastSynced markers!
                panel.dispose();
            }

            assertEquals("", env.getUapHomePath());
            assertEquals("", env.getLastSyncedHomePath());
            assertEquals("", env.getLastSyncedWebApp());
            assertEquals("", env.getLastSyncedZeroMutationMode());
        } finally {
            env.setUapHomePath(previousHome);
            env.setLastSyncedHomePath(previousSyncedHome);
            env.setLastSyncedWebApp(previousSyncedApp);
            env.setLastSyncedZeroMutationMode(previousSyncedMode);
            com.intellij.openapi.util.io.FileUtil.delete(homeA.toFile());
            com.intellij.openapi.util.io.FileUtil.delete(homeB.toFile());
        }
    }
}
