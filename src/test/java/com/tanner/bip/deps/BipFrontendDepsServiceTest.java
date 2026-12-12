package com.tanner.bip.deps;

import com.tanner.bip.yms.action.StartBipFrontendDevAction;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public class BipFrontendDepsServiceTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void mergesRegistryLinePreservingOtherNpmrcEntries() {
        String existing = "# project npmrc\nlegacy-peer-deps=true\nregistry = https://old.example.com/npm/\nalways-auth=false\n";
        String merged = BipFrontendDepsService.mergeRegistryLine(
                existing,
                "https://repo.yyrd.com/artifactory/api/npm/ynpm-all/"
        );
        Assert.assertTrue(merged.contains("# project npmrc"));
        Assert.assertTrue(merged.contains("legacy-peer-deps=true"));
        Assert.assertTrue(merged.contains("registry=https://repo.yyrd.com/artifactory/api/npm/ynpm-all/"));
        Assert.assertFalse(merged.contains("old.example.com"));
        Assert.assertTrue(merged.contains("always-auth=false"));
    }

    @Test
    public void scansMdfAndTneProjectsWhileIgnoringExcludedFolders() throws Exception {
        Path root = temp.getRoot().toPath();

        Path mdfDir = Files.createDirectories(root.resolve("demo-fe"));
        Files.writeString(
                mdfDir.resolve("package.json"),
                "{\"name\":\"demo-fe\",\"domainKey\":\"yonbip-fi-demo\",\"scripts\":{\"dev\":\"webpack\",\"build\":\"node build.js\"}}",
                StandardCharsets.UTF_8
        );
        Files.writeString(mdfDir.resolve("build.js"), "// mdf build", StandardCharsets.UTF_8);

        Path tneDir = Files.createDirectories(root.resolve("demo-tne"));
        Files.createDirectories(tneDir.resolve("apps"));
        Files.writeString(
                tneDir.resolve("package.json"),
                "{\"name\":\"demo-tne\",\"scripts\":{\"start\":\"vite\"}}",
                StandardCharsets.UTF_8
        );

        Path ignoredNodeMod = Files.createDirectories(mdfDir.resolve("node_modules/some-pkg"));
        Files.writeString(ignoredNodeMod.resolve("package.json"), "{\"name\":\"some-pkg\"}", StandardCharsets.UTF_8);

        Path ignoredDisks = Files.createDirectories(root.resolve("disks/disc1"));
        Files.writeString(ignoredDisks.resolve("package.json"), "{\"name\":\"ignored-disc\"}", StandardCharsets.UTF_8);

        List<BipFrontendProjectScanner.FeProjectInfo> scanned = BipFrontendProjectScanner.scanWorkspace(root, 4);
        Assert.assertEquals(2, scanned.size());

        BipFrontendProjectScanner.FeProjectInfo mdf = scanned.stream()
                .filter(p -> p.getName().equals("demo-fe"))
                .findFirst()
                .orElseThrow();
        Assert.assertEquals(BipFrontendProjectScanner.FeFramework.MDF, mdf.getFramework());
        Assert.assertEquals("yonbip-fi-demo", mdf.getDomainKey());

        BipFrontendProjectScanner.FeProjectInfo tne = scanned.stream()
                .filter(p -> p.getName().equals("demo-tne"))
                .findFirst()
                .orElseThrow();
        Assert.assertEquals(BipFrontendProjectScanner.FeFramework.TNE, tne.getFramework());
    }

    @Test
    public void discoversFnmXdgNodeInstallationsAndSortsSemverNumerically() throws Exception {
        Path fakeHome = temp.newFolder("fake-home").toPath();
        Path fnmV20 = Files.createDirectories(
                fakeHome.resolve(".local/share/fnm/node-versions/v20.11.1/installation/bin"));
        Path fnmV26 = Files.createDirectories(
                fakeHome.resolve(".local/share/fnm/node-versions/v26.14.0/installation/bin"));
        Path fnmV9 = Files.createDirectories(
                fakeHome.resolve(".local/share/fnm/node-versions/v9.11.2/installation/bin"));

        List<Path> candidates = BipFrontendDepsService.collectCandidateNodeBinDirs(
                fakeHome.toString(),
                "/usr/bin:/bin",
                null
        );

        int idx26 = candidates.indexOf(fnmV26);
        int idx20 = candidates.indexOf(fnmV20);
        int idx9 = candidates.indexOf(fnmV9);
        Assert.assertTrue("fnm XDG v26 bin dir should be discovered", idx26 >= 0);
        Assert.assertTrue("v26.14.0 should rank ahead of v20.11.1", idx26 < idx20);
        Assert.assertTrue("v20.11.1 should rank ahead of v9.11.2", idx20 < idx9);
    }

    @Test
    public void distinguishesModuleCodeFromDomainKeyFiltersBannerScriptsAndPrefersDebugForMdf() throws Exception {
        Path root = temp.newFolder("fe-multi").toPath();

        // MDF project where package.json name == domainKey == BE code, while module.xml has distinct `-fe` code
        Path mdfDir = Files.createDirectories(root.resolve("i-fi-demo-fe"));
        Files.writeString(
                mdfDir.resolve("package.json"),
                """
                {
                  "name": "i-fi-demo",
                  "domainKey": "i-fi-demo",
                  "scripts": {
                    "_debug-s_": ">>> debug start >>>",
                    "debug": "concurrently debug:extend debug:server",
                    "start": "node server.js",
                    "build": "npm run build:server && npm run build:extend"
                  },
                  "dependencies": { "@mdf/create-app": "15.7" }
                }
                """,
                StandardCharsets.UTF_8
        );
        Files.writeString(
                mdfDir.resolve("module.xml"),
                "<module name=\"i-fi-demo-fe\" description=\"FE\"><nginx_mode>mdf</nginx_mode></module>",
                StandardCharsets.UTF_8
        );

        // YNF project using yds-scripts and nginx_mode=ucf
        Path ynfDir = Files.createDirectories(root.resolve("ynf-i-fi-demo"));
        Files.writeString(
                ynfDir.resolve("package.json"),
                """
                {
                  "name": "ynf-i-fi-demo",
                  "scripts": { "start": "yds-scripts start", "build": "yds-scripts build" },
                  "devDependencies": { "yds-scripts": "latest" }
                }
                """,
                StandardCharsets.UTF_8
        );
        Files.writeString(
                ynfDir.resolve("module.xml"),
                "<module name=\"ynf-i-fi-demo\"><nginx_mode>ucf</nginx_mode></module>",
                StandardCharsets.UTF_8
        );

        List<BipFrontendProjectScanner.FeProjectInfo> projects = BipFrontendProjectScanner.scanWorkspace(root, 4);
        Assert.assertEquals(2, projects.size());

        BipFrontendProjectScanner.FeProjectInfo mdf = projects.stream()
                .filter(p -> p.getModuleCode().equals("i-fi-demo-fe"))
                .findFirst()
                .orElseThrow();
        Assert.assertEquals("i-fi-demo", mdf.getDomainKey());
        Assert.assertEquals(BipFrontendProjectScanner.FeFramework.MDF, mdf.getFramework());
        Assert.assertFalse(mdf.getScripts().contains("_debug-s_"));
        Assert.assertEquals(
                "debug",
                StartBipFrontendDevAction.Companion.pickDefaultDevScript(mdf.getScripts(), mdf.getFramework())
        );

        BipFrontendProjectScanner.FeProjectInfo ynf = projects.stream()
                .filter(p -> p.getModuleCode().equals("ynf-i-fi-demo"))
                .findFirst()
                .orElseThrow();
        Assert.assertEquals(BipFrontendProjectScanner.FeFramework.YNF, ynf.getFramework());
    }

    @Test
    public void computesNpmRegistryPlanPreferringReachablePublicYonyouRepoWithIntranetFallback() {
        // 1. Private cloud workbench + repo.yyrd.com reachable -> primary repo.yyrd.com, fallback private cloud
        BipFrontendDepsService.ResolvedNpmRegistryPlan hybridPlan = BipFrontendDepsService.computeNpmRegistryPlan(
                "",
                "http://192.0.2.10",
                url -> true
        );
        Assert.assertEquals("https://repo.yyrd.com/artifactory/api/npm/ynpm-all/", hybridPlan.getPrimaryRegistry());
        Assert.assertEquals("http://192.0.2.10/artifactory/api/npm/ynpm-all/", hybridPlan.getFallbackRegistry());
        Assert.assertEquals(BipFrontendDepsService.RegistrySourceReason.PUBLIC_YONYOU_REACHABLE, hybridPlan.getSourceReason());

        // 2. Private cloud workbench + offline intranet (repo.yyrd.com unreachable) -> private cloud mirror
        BipFrontendDepsService.ResolvedNpmRegistryPlan offlinePlan = BipFrontendDepsService.computeNpmRegistryPlan(
                "",
                "http://192.0.2.10",
                url -> false
        );
        Assert.assertEquals("http://192.0.2.10/artifactory/api/npm/ynpm-all/", offlinePlan.getPrimaryRegistry());
        Assert.assertNull(offlinePlan.getFallbackRegistry());
        Assert.assertEquals(BipFrontendDepsService.RegistrySourceReason.PRIVATE_INTRANET_FALLBACK, offlinePlan.getSourceReason());

        // 3. Explicit manual registry always wins without probing
        BipFrontendDepsService.ResolvedNpmRegistryPlan explicitPlan = BipFrontendDepsService.computeNpmRegistryPlan(
                "https://custom-npm.example.com/repository/",
                "http://192.0.2.10",
                url -> {
                    Assert.fail("Probe should not run when explicit npmRegistryUrl is configured");
                    return false;
                }
        );
        Assert.assertEquals("https://custom-npm.example.com/repository/", explicitPlan.getPrimaryRegistry());
        Assert.assertEquals(BipFrontendDepsService.RegistrySourceReason.EXPLICIT_CONFIG, explicitPlan.getSourceReason());
    }

    @Test
    public void injectsRegistryViaCliAndEnvironmentWithoutMutatingTrackedNpmrc() throws Exception {
        Path feDir = temp.newFolder("tracked-fe").toPath();
        Path fakeBinDir = temp.newFolder("fake-node-bin").toPath();
        boolean isWin = System.getProperty("os.name", "").toLowerCase().contains("win");
        Path fakeNpm = fakeBinDir.resolve(isWin ? "npm.cmd" : "npm");
        Path fakeNode = fakeBinDir.resolve(isWin ? "node.exe" : "node");
        Files.writeString(fakeNpm, "", StandardCharsets.UTF_8);
        Files.writeString(fakeNode, "", StandardCharsets.UTF_8);

        Path npmrc = feDir.resolve(".npmrc");
        String originalNpmrc = "registry=http://192.0.2.10/artifactory/api/npm/ynpm-all\n";
        Files.writeString(npmrc, originalNpmrc, StandardCharsets.UTF_8);

        com.intellij.execution.configurations.GeneralCommandLine installCmd =
                BipFrontendDepsService.INSTANCE.createIsolatedNodeCommandLine(
                        fakeNpm,
                        feDir,
                        List.of("install", "--registry=https://repo.yyrd.com/artifactory/api/npm/ynpm-all/", "--strict-ssl=false", "--legacy-peer-deps"),
                        fakeBinDir.toString(),
                        "https://repo.yyrd.com/artifactory/api/npm/ynpm-all/"
                );

        Assert.assertTrue(installCmd.getParametersList().getList()
                .contains("--registry=https://repo.yyrd.com/artifactory/api/npm/ynpm-all/"));
        Assert.assertEquals(
                "https://repo.yyrd.com/artifactory/api/npm/ynpm-all/",
                installCmd.getEnvironment().get("npm_config_registry")
        );
        Assert.assertEquals(
                "Git-tracked .npmrc must remain untouched on disk",
                originalNpmrc,
                Files.readString(npmrc, StandardCharsets.UTF_8)
        );
        Assert.assertFalse(
                "NODE_TLS_REJECT_UNAUTHORIZED must not be disabled by default",
                installCmd.getEnvironment().containsKey("NODE_TLS_REJECT_UNAUTHORIZED")
        );

        // Enterprise CA configured -> injects NODE_EXTRA_CA_CERTS & npm_config_cafile while preserving TLS verification
        com.intellij.execution.configurations.GeneralCommandLine caCmd =
                BipFrontendDepsService.INSTANCE.createIsolatedNodeCommandLine(
                        fakeNpm,
                        feDir,
                        List.of("install"),
                        fakeBinDir.toString(),
                        "https://nexus.internal.example.com/npm/",
                        false,
                        "/etc/ssl/corp-root-ca.pem"
                );
        Assert.assertEquals("/etc/ssl/corp-root-ca.pem", caCmd.getEnvironment().get("NODE_EXTRA_CA_CERTS"));
        Assert.assertEquals("/etc/ssl/corp-root-ca.pem", caCmd.getEnvironment().get("npm_config_cafile"));
        Assert.assertFalse(caCmd.getEnvironment().containsKey("NODE_TLS_REJECT_UNAUTHORIZED"));

        // Explicit opt-in skipSslVerify -> sets NODE_TLS_REJECT_UNAUTHORIZED=0 for legacy self-signed intranet mirrors
        com.intellij.execution.configurations.GeneralCommandLine relaxedCmd =
                BipFrontendDepsService.INSTANCE.createIsolatedNodeCommandLine(
                        fakeNpm,
                        feDir,
                        List.of("install", "--strict-ssl=false"),
                        fakeBinDir.toString(),
                        "https://10.0.0.5/npm/",
                        true,
                        null
                );
        Assert.assertEquals("0", relaxedCmd.getEnvironment().get("NODE_TLS_REJECT_UNAUTHORIZED"));
    }

    @Test
    public void userStoppedNpmProcessSuppressesFallbackRegistryRetry() throws Exception {
        String primary = "https://registry.yonyoucloud.com/";
        String fallback = "https://bip-intranet.example.com/artifactory/api/npm/ynpm-all/";

        Assert.assertTrue(
                "Natural non-zero exit must trigger fallback registry retry",
                BipFrontendDepsService.shouldRetryWithFallbackRegistry(1, false, primary, fallback, false)
        );
        Assert.assertFalse(
                "User-stopped process must NEVER trigger a second fallback npm install!",
                BipFrontendDepsService.shouldRetryWithFallbackRegistry(143, true, primary, fallback, false)
        );
        Assert.assertFalse(
                "Successful exit must not retry",
                BipFrontendDepsService.shouldRetryWithFallbackRegistry(0, false, primary, fallback, false)
        );

        boolean isWin = com.intellij.openapi.util.SystemInfo.isWindows;
        com.intellij.execution.configurations.GeneralCommandLine naturalFailCmd = isWin
                ? new com.intellij.execution.configurations.GeneralCommandLine("cmd.exe", "/c", "exit 2")
                : new com.intellij.execution.configurations.GeneralCommandLine("sh", "-c", "exit 2");
        BipProcessConsoleRunner.TrackedOSProcessHandler naturalHandler =
                new BipProcessConsoleRunner.TrackedOSProcessHandler(naturalFailCmd);
        naturalHandler.startNotify();
        Assert.assertTrue(naturalHandler.waitFor(5000));
        Assert.assertFalse("Natural non-zero exit must keep isStoppedByUser=false", naturalHandler.isStoppedByUser());

        com.intellij.execution.configurations.GeneralCommandLine longCmd = isWin
                ? new com.intellij.execution.configurations.GeneralCommandLine("ping", "-n", "15", "127.0.0.1")
                : new com.intellij.execution.configurations.GeneralCommandLine("sleep", "15");
        BipProcessConsoleRunner.TrackedOSProcessHandler stoppedHandler =
                new BipProcessConsoleRunner.TrackedOSProcessHandler(longCmd);
        stoppedHandler.startNotify();
        stoppedHandler.destroyProcess();
        Assert.assertTrue(stoppedHandler.waitFor(5000));
        Assert.assertTrue("destroyProcess() must mark isStoppedByUser=true", stoppedHandler.isStoppedByUser());
        Assert.assertEquals(
                BipProcessConsoleRunner.TerminationKind.STOPPED,
                stoppedHandler.getTerminationKind()
        );

        // Detaching a running process fires exitCode=0 in IntelliJ OSProcessHandler, so TrackedOSProcessHandler MUST
        // record TerminationKind.DETACHED, InstallBipFrontendDepsAction MUST abort the remaining install queue,
        // and runCleanupWhenProcessExits MUST defer workspace deletion until the detached OS child process actually exits!
        com.intellij.execution.configurations.GeneralCommandLine detachCmd = isWin
                ? new com.intellij.execution.configurations.GeneralCommandLine("ping", "-n", "3", "127.0.0.1")
                : new com.intellij.execution.configurations.GeneralCommandLine("sleep", "1");
        BipProcessConsoleRunner.TrackedOSProcessHandler detachedHandler =
                new BipProcessConsoleRunner.TrackedOSProcessHandler(detachCmd);
        java.util.concurrent.atomic.AtomicReference<BipProcessConsoleRunner.ProcessRunOutcome> detachedOutcomeRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        detachedHandler.addProcessListener(new com.intellij.execution.process.ProcessListener() {
            @Override
            public void processTerminated(com.intellij.execution.process.ProcessEvent event) {
                detachedOutcomeRef.set(new BipProcessConsoleRunner.ProcessRunOutcome(
                        event.getExitCode(),
                        detachedHandler.getTerminationKind(),
                        detachedHandler.getProcess()
                ));
            }
        });
        detachedHandler.startNotify();
        detachedHandler.detachProcess();
        Assert.assertTrue(detachedHandler.waitFor(5000));
        BipProcessConsoleRunner.ProcessRunOutcome detachedOutcome = detachedOutcomeRef.get();
        Assert.assertNotNull(detachedOutcome);
        Assert.assertEquals(0, detachedOutcome.getExitCode());
        Assert.assertEquals(BipProcessConsoleRunner.TerminationKind.DETACHED, detachedOutcome.getTerminationKind());
        Assert.assertFalse("Detached process with exitCode=0 must NOT count as normal success!", detachedOutcome.isSuccess());
        Assert.assertNotNull(detachedOutcome.getOsProcess());

        java.util.concurrent.atomic.AtomicBoolean cleanedUp = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.CountDownLatch cleanupLatch = new java.util.concurrent.CountDownLatch(1);
        boolean wasAliveAtDetachCallback = detachedOutcome.getOsProcess().isAlive();
        BipProcessConsoleRunner.runCleanupWhenProcessExits(detachedOutcome.getOsProcess(), null, () -> {
            cleanedUp.set(true);
            cleanupLatch.countDown();
        });
        if (wasAliveAtDetachCallback) {
            Assert.assertFalse(
                    "Detached staging directory cleanup MUST NOT run immediately while detached OS process is still alive!",
                    cleanedUp.get()
            );
        }
        Assert.assertTrue(
                "Deferred cleanup must fire once the detached OS child process actually exits",
                cleanupLatch.await(5, java.util.concurrent.TimeUnit.SECONDS)
        );
        Assert.assertFalse(detachedOutcome.getOsProcess().isAlive());

        // Disposing parent Disposable (e.g. closing Project) while a detached process is still alive terminates it and cleans up immediately
        com.intellij.execution.configurations.GeneralCommandLine longDetachedCmd = isWin
                ? new com.intellij.execution.configurations.GeneralCommandLine("ping", "-n", "15", "127.0.0.1")
                : new com.intellij.execution.configurations.GeneralCommandLine("sleep", "15");
        Process rawDetachedProc = longDetachedCmd.createProcess();
        com.intellij.openapi.Disposable parentDisposable = com.intellij.openapi.util.Disposer.newDisposable("test-project-close");
        java.util.concurrent.atomic.AtomicBoolean disposedCleanup = new java.util.concurrent.atomic.AtomicBoolean(false);
        BipProcessConsoleRunner.runCleanupWhenProcessExits(rawDetachedProc, parentDisposable, () -> disposedCleanup.set(true));
        Assert.assertFalse(disposedCleanup.get());
        com.intellij.openapi.util.Disposer.dispose(parentDisposable);
        Assert.assertTrue("Disposing parent must run cleanup immediately", disposedCleanup.get());
        Assert.assertFalse("Disposing parent must terminate lingering detached process", rawDetachedProc.isAlive());

        Assert.assertEquals(
                com.tanner.bip.deps.action.InstallBipFrontendDepsAction.QueueContinuationDecision.ABORT_DETACHED,
                com.tanner.bip.deps.action.InstallBipFrontendDepsAction.decideQueueContinuation(detachedOutcome)
        );
        Assert.assertEquals(
                com.tanner.bip.deps.action.InstallBipFrontendDepsAction.QueueContinuationDecision.ABORT_STOPPED,
                com.tanner.bip.deps.action.InstallBipFrontendDepsAction.decideQueueContinuation(
                        new BipProcessConsoleRunner.ProcessRunOutcome(0, BipProcessConsoleRunner.TerminationKind.STOPPED)
                )
        );
        Assert.assertEquals(
                com.tanner.bip.deps.action.InstallBipFrontendDepsAction.QueueContinuationDecision.ADVANCE,
                com.tanner.bip.deps.action.InstallBipFrontendDepsAction.decideQueueContinuation(
                        new BipProcessConsoleRunner.ProcessRunOutcome(0, BipProcessConsoleRunner.TerminationKind.NORMAL)
                )
        );
        Assert.assertEquals(
                com.tanner.bip.deps.action.InstallBipFrontendDepsAction.QueueContinuationDecision.ABORT_FAILED,
                com.tanner.bip.deps.action.InstallBipFrontendDepsAction.decideQueueContinuation(
                        new BipProcessConsoleRunner.ProcessRunOutcome(1, BipProcessConsoleRunner.TerminationKind.NORMAL)
                )
        );
    }
}
