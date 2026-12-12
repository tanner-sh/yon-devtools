package com.tanner;

import com.intellij.execution.RunManager;
import com.intellij.execution.RunnerAndConfigurationSettings;
import com.intellij.execution.application.ApplicationConfiguration;
import com.intellij.execution.application.ApplicationConfigurationType;
import com.intellij.openapi.options.ConfigurationException;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.io.FileUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.tanner.base.BusinessException;
import com.tanner.base.UapProjectEnvironment;
import com.tanner.bip.config.BipConfigPanel;
import com.tanner.bip.config.BipCredentialStore;
import com.tanner.bip.config.BipProjectSettings;
import com.tanner.bip.yms.YmsRunConfigGenerator;
import com.tanner.bip.ypr.YprCtlMavenResolver;
import com.tanner.devconfig.UapDevConfigPanel;

import javax.swing.JLabel;
import java.awt.Component;
import java.awt.Container;
import java.beans.PropertyChangeListener;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/**
 * Platform-fixture regression tests for R06, R11, R12, and R15 (project-local override).
 */
public class RecheckPlatformRegressionTest extends BasePlatformTestCase {

    // R06: Clicking Sync + Save on the very same EDT turn after creating UapDevConfigPanel must respect saved activeWebApp
    public void testR06_uapDevConfigPanelImmediateSyncAndSaveTargetsSavedWebApp() throws Exception {
        Project project = getProject();
        UapProjectEnvironment env = UapProjectEnvironment.getInstance(project);
        assertNotNull(env);

        String prevHome = env.getUapHomePath();
        String prevApp = env.getActiveWebApp();
        String prevSyncedHome = env.getLastSyncedHomePath();
        String prevSyncedApp = env.getLastSyncedWebApp();
        String prevSyncedMode = env.getLastSyncedZeroMutationMode();

        Path home = Files.createTempDirectory("r06-multi-app-home");
        UapDevConfigPanel panel = null;
        try {
            Files.writeString(
                    Files.createDirectories(home.resolve("hotwebs/nccloud/WEB-INF")).resolve("web.xml"),
                    "<web-app/>", StandardCharsets.UTF_8
            );
            Files.writeString(
                    Files.createDirectories(home.resolve("hotwebs/nccloud1/WEB-INF")).resolve("web.xml"),
                    "<web-app/>", StandardCharsets.UTF_8
            );

            env.setUapHomePath(home.toString());
            env.setActiveWebApp("nccloud1");
            env.setLastSyncedHomePath("");
            env.setLastSyncedWebApp("");

            // Create panel and immediately click Sync + Save on the SAME EDT turn (before async profile thread finishes!)
            panel = new UapDevConfigPanel(project, true);
            panel.getSetLibBtn().doClick();
            panel.saveAll();

            assertEquals("Saved activeWebApp must stay nccloud1", "nccloud1", env.getActiveWebApp());
            assertEquals("Synced WebApp must match saved nccloud1, never default nccloud!", "nccloud1", env.getLastSyncedWebApp());
        } finally {
            if (panel != null) panel.dispose();
            env.setUapHomePath(prevHome);
            env.setActiveWebApp(prevApp);
            env.setLastSyncedHomePath(prevSyncedHome);
            env.setLastSyncedWebApp(prevSyncedApp);
            env.setLastSyncedZeroMutationMode(prevSyncedMode);
            FileUtil.delete(home.toFile());
        }
    }

    // R11: Switching workbench URL and failing at the tail of apply() must restore origin A's manual session cookie intact
    public void testR11_bipConfigPanelRollbackRestoresOriginAManualCookieSlot() throws Exception {
        Project project = getProject();
        BipProjectSettings.State state = BipProjectSettings.getInstance(project).getState();
        String prevWb = state.getWorkbenchUrl();
        String prevAk = state.getAccessKey();

        BipConfigPanel panel = null;
        try {
            state.setWorkbenchUrl("https://wb-a.example.com");
            state.setAccessKey("ak-a");
            BipCredentialStore.setManualSessionCookie(project, "yht_access_token=cookie-from-A", "https://wb-a.example.com");
            BipCredentialStore.setAutoSessionCookie(project, "yht_access_token=auto-from-A", "https://wb-a.example.com");

            panel = new BipConfigPanel(project);
            panel.getWorkbenchUrlField().setText("https://wb-b.example.com");
            panel.getManualCookieField().setText("yht_access_token=new-cookie-for-B");

            // Inject a one-shot failure during refreshAutoCookieStatus() at the very tail of apply()
            JLabel statusLabel = findLabelContaining(panel.getComponent(), "联调浏览器会话状态");
            assertNotNull("Expected autoCookieStatusLabel in BipConfigPanel", statusLabel);
            statusLabel.setText("force-diff-before-apply");
            AtomicBoolean failOnce = new AtomicBoolean(true);
            PropertyChangeListener injector = evt -> {
                if ("text".equals(evt.getPropertyName()) && failOnce.compareAndSet(true, false)) {
                    throw new RuntimeException("injected-tail-failure");
                }
            };
            statusLabel.addPropertyChangeListener(injector);

            try {
                panel.apply();
                fail("Expected ConfigurationException from injected tail failure");
            } catch (ConfigurationException expected) {
                assertTrue(expected.getMessageHtml().toString().contains("injected-tail-failure"));
            } finally {
                statusLabel.removePropertyChangeListener(injector);
            }

            // State and BOTH origin A cookies MUST be rolled back intact!
            assertEquals("https://wb-a.example.com", state.getWorkbenchUrl());
            assertEquals(
                    "Origin A manual cookie must NOT be erased by rollback!",
                    "yht_access_token=cookie-from-A",
                    BipCredentialStore.getManualSessionCookie(project, "https://wb-a.example.com")
            );
            assertEquals(
                    "Origin A auto cookie must be restored by rollback!",
                    "yht_access_token=auto-from-A",
                    BipCredentialStore.getAutoSessionCookie(project, "https://wb-a.example.com")
            );

            // Re-applying after removing the fault commits cleanly to B
            panel.apply();
            assertEquals("https://wb-b.example.com", state.getWorkbenchUrl());
            assertEquals(
                    "yht_access_token=new-cookie-for-B",
                    BipCredentialStore.getManualSessionCookie(project, "https://wb-b.example.com")
            );
        } finally {
            if (panel != null) panel.dispose();
            BipCredentialStore.setManualSessionCookie(project, "");
            BipCredentialStore.setAutoSessionCookie(project, "");
            state.setWorkbenchUrl(prevWb);
            state.setAccessKey(prevAk);
        }
    }

    // R12: User-created same-named YMS launcher with YDS_STATE=debugging (no plugin scope marker) must NOT be hijacked
    public void testR12_customSameNamedYmsRunConfigWithYdsStateIsNotHijacked() {
        Project project = getProject();
        RunManager runManager = RunManager.getInstance(project);
        RunnerAndConfigurationSettings userSettings = runManager.createConfiguration(
                YmsRunConfigGenerator.DEFAULT_RUN_CONFIG_NAME,
                ApplicationConfigurationType.class
        );
        ApplicationConfiguration userConf = (ApplicationConfiguration) userSettings.getConfiguration();
        userConf.setMainClassName(YmsRunConfigGenerator.YMS_MAIN_CLASS);
        Map<String, String> customEnvs = new LinkedHashMap<>();
        customEnvs.put("YDS_STATE", "debugging");
        customEnvs.put("MY_CUSTOM_FLAG", "keep-me");
        userConf.setEnvs(customEnvs);
        userConf.setWorkingDirectory("/tmp/my-custom-yms");
        runManager.addConfiguration(userSettings);

        try {
            assertFalse(
                    "Manual YMS launcher with generic YDS_STATE=debugging must NOT be misclassified as plugin-managed",
                    YmsRunConfigGenerator.isPluginGeneratedYmsApplicationConfig(userConf)
            );
            kotlin.Pair<RunnerAndConfigurationSettings, String> target =
                    YmsRunConfigGenerator.resolveManagedRunConfigurationTarget(runManager);
            assertNull("Must allocate a separate managed config instead of overwriting user's YMS config", target.getFirst());
            assertEquals(YmsRunConfigGenerator.DEFAULT_RUN_CONFIG_NAME + " (Managed)", target.getSecond());
        } finally {
            runManager.removeConfiguration(userSettings);
        }
    }

    // R15: Arbitrary disk/iuap-ypr-ctl.jar inside the project workspace must NOT override the configured Maven version
    public void testR15_projectLocalDiskJarDoesNotImplicitlyOverrideConfiguredVersion() throws Exception {
        Project project = getProject();
        String basePath = project.getBasePath();
        assertNotNull(basePath);
        Path fakeDiskJar = Paths.get(basePath, "disk/iuap-ypr-ctl.jar");
        Files.createDirectories(fakeDiskJar.getParent());
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(fakeDiskJar))) {
            jos.putNextEntry(new JarEntry("readme.txt"));
            jos.write("fake-jar".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }

        BipProjectSettings.State state = BipProjectSettings.getInstance(project).getState();
        String prevCustom = state.getYprCtlCustomJarPath();
        String prevVer = state.getYprCtlVersion();
        try {
            state.setYprCtlCustomJarPath("");
            state.setYprCtlVersion("99.99.99-NONEXISTENT");

            // Even if disk/iuap-ypr-ctl.jar exists, resolveYprCtlJar must NOT return it;
            // and if the user points customJarPath at it explicitly, validation must reject it!
            state.setYprCtlCustomJarPath(fakeDiskJar.toString());
            try {
                YprCtlMavenResolver.resolveYprCtlJar(project, null);
                fail("Expected BusinessException rejecting unverified custom JAR");
            } catch (BusinessException expected) {
                assertTrue(expected.getMessage().contains("校验失败"));
            }
        } finally {
            state.setYprCtlCustomJarPath(prevCustom);
            state.setYprCtlVersion(prevVer);
            FileUtil.delete(fakeDiskJar.getParent().toFile());
        }
    }

    private static JLabel findLabelContaining(Component root, String text) {
        if (root instanceof JLabel label && label.getText() != null && label.getText().contains(text)) {
            return label;
        }
        if (root instanceof Container container) {
            for (Component child : container.getComponents()) {
                JLabel found = findLabelContaining(child, text);
                if (found != null) return found;
            }
        }
        return null;
    }
}
