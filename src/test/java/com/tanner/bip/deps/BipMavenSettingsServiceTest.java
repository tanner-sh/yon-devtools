package com.tanner.bip.deps;

import com.tanner.bip.config.BipProjectSettings;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public class BipMavenSettingsServiceTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void rendersSettingsXmlWithUpdatePolicyAlwaysAndStripsTrailingPath() {
        String xml = BipMavenSettingsService.renderSettingsXml(
                "http://192.0.2.10/artifactory/repository/",
                null,
                null
        );
        Assert.assertTrue(xml.contains("http://maven.apache.org/SETTINGS/1.2.0"));
        Assert.assertTrue(xml.contains("https://maven.apache.org/xsd/settings-1.2.0.xsd"));
        Assert.assertTrue(xml.contains("<url>http://192.0.2.10/artifactory/repository/</url>"));
        Assert.assertTrue(xml.contains("<url>https://repo.yyrd.com/artifactory/yonyou-public/</url>"));
        Assert.assertTrue(xml.contains("<url>http://192.0.2.10/artifactory/repository</url>"));
        Assert.assertTrue(xml.contains("<updatePolicy>always</updatePolicy>"));
        Assert.assertTrue(xml.contains("<activeProfile>jfrog</activeProfile>"));
        Assert.assertTrue(xml.contains("<id>maven-default-http-blocker</id>"));
        Assert.assertTrue(xml.contains("<blocked>false</blocked>"));
        Assert.assertFalse(xml.contains("<username>"));
    }

    @Test
    public void escapesCredentialsInServerBlockWhenProvided() {
        String xml = BipMavenSettingsService.renderSettingsXml(
                "repo.internal.example.com:8443",
                "dev&admin",
                "p@ss<1>"
        );
        Assert.assertTrue(xml.contains("<url>https://repo.internal.example.com:8443/artifactory/repository/</url>"));
        Assert.assertTrue(xml.contains("<username>dev&amp;admin</username>"));
        Assert.assertTrue(xml.contains("<password>p@ss&lt;1&gt;</password>"));
    }

    @Test
    public void derivesPrivateCloudMavenAndNpmReposFromWorkbenchUrlWhileKeepingPublicCloudDefault() {
        // Private cloud IP / enterprise domain -> follows workbenchOrigin
        Assert.assertEquals(
                "http://192.0.2.10",
                BipProjectSettings.deriveEffectiveMavenRepoDomain("", "http://192.0.2.10")
        );
        Assert.assertEquals(
                "http://192.0.2.10/artifactory/api/npm/ynpm-all/",
                BipProjectSettings.deriveEffectiveNpmRegistryUrl("", "http://192.0.2.10")
        );

        // Public cloud *.yonyoucloud.com -> uses https://repo.yyrd.com
        Assert.assertEquals(
                "https://repo.yyrd.com",
                BipProjectSettings.deriveEffectiveMavenRepoDomain("", "https://c2.yonyoucloud.com")
        );
        Assert.assertEquals(
                "https://repo.yyrd.com/artifactory/api/npm/ynpm-all/",
                BipProjectSettings.deriveEffectiveNpmRegistryUrl("", "https://c2.yonyoucloud.com")
        );

        // Explicit manual override to repo.yyrd.com on a private cloud project must NEVER be overwritten
        Assert.assertEquals(
                "https://repo.yyrd.com/artifactory/api/npm/ynpm-all/",
                BipProjectSettings.deriveEffectiveNpmRegistryUrl(
                        "https://repo.yyrd.com/artifactory/api/npm/ynpm-all/",
                        "http://192.0.2.10"
                )
        );
    }

    @Test
    public void stripsUnwritableForeignLocalRepositoryIntoYoncodeCloneAndPurgesLastUpdatedCache() throws Exception {
        Path ws = tempFolder.newFolder("demo_bipv5").toPath();
        Path rootSettings = ws.resolve("settings.xml");
        String foreignXml = """
                <settings xmlns="http://maven.apache.org/SETTINGS/1.0.0"
                          xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                          xsi:schemaLocation="http://maven.apache.org/SETTINGS/1.0.0 http://maven.apache.org/xsd/settings-1.0.0.xsd">
                    <localRepository>Z:/nonexistent_colleague_drive/yonbuilderRepository</localRepository>
                    <profiles>
                        <profile>
                            <id>jfrog</id>
                            <repositories>
                                <repository>
                                    <id>jfrog</id>
                                    <url>http://192.0.2.10/artifactory/repository/</url>
                                </repository>
                            </repositories>
                        </profile>
                    </profiles>
                </settings>
                """;
        Files.writeString(rootSettings, foreignXml, StandardCharsets.UTF_8);

        Path managedTarget = ws.resolve(".yon-devtools/maven/settings.xml");
        BipMavenSettingsService.SanitizedRootSettings result =
                BipMavenSettingsService.prepareUsableRootSettingsXml(rootSettings, managedTarget);

        Assert.assertEquals(managedTarget, result.getEffectiveSettingsPath());
        Assert.assertEquals("Z:/nonexistent_colleague_drive/yonbuilderRepository", result.getStrippedForeignLocalRepo());
        Assert.assertTrue(result.getInjectedHttpUnblockMirror());
        Assert.assertTrue(result.getInjectedYonyouPublicFallback());
        Assert.assertTrue(result.getUpgradedSchemaTo120());
        Assert.assertTrue(Files.isRegularFile(ws.resolve(".yon-devtools/.gitignore")));
        String clonedContent = Files.readString(managedTarget, StandardCharsets.UTF_8);
        Assert.assertFalse(clonedContent.contains("<localRepository>"));
        Assert.assertFalse(clonedContent.contains("SETTINGS/1.0.0"));
        Assert.assertTrue(clonedContent.contains("http://maven.apache.org/SETTINGS/1.2.0"));
        Assert.assertTrue(clonedContent.contains("https://maven.apache.org/xsd/settings-1.2.0.xsd"));
        Assert.assertTrue(clonedContent.contains("http://192.0.2.10/artifactory/repository/"));
        Assert.assertTrue(clonedContent.contains("https://repo.yyrd.com/artifactory/yonyou-public/"));
        Assert.assertTrue(clonedContent.contains("<id>maven-default-http-blocker</id>"));
        // Original git-tracked settings.xml must remain untouched
        Assert.assertEquals(foreignXml, Files.readString(rootSettings, StandardCharsets.UTF_8));

        // Verify *.lastUpdated and _remote.repositories cache cleanup under com/yonyou
        Path fakeM2 = tempFolder.newFolder("fake-m2").toPath();
        Path parentDir = Files.createDirectories(fakeM2.resolve("com/yonyou/iuap/yonbip-eco-parent/5.0.0.0-RELEASE"));
        Path lastUpdated = parentDir.resolve("yonbip-eco-parent-5.0.0.0-RELEASE.pom.lastUpdated");
        Path resolverStatus = parentDir.resolve("resolver-status.properties");
        Path remoteRepos = parentDir.resolve("_remote.repositories");
        Path validPom = parentDir.resolve("yonbip-eco-parent-5.0.0.0-RELEASE.pom");
        Files.writeString(lastUpdated, "cached-404", StandardCharsets.UTF_8);
        Files.writeString(resolverStatus, "status", StandardCharsets.UTF_8);
        Files.writeString(remoteRepos, "pom>yonyou-public=", StandardCharsets.UTF_8);
        Files.writeString(validPom, "<project/>", StandardCharsets.UTF_8);

        int purged = BipMavenSettingsService.purgeYonyouLastUpdatedCache(fakeM2);
        Assert.assertEquals(3, purged);
        Assert.assertFalse(Files.exists(lastUpdated));
        Assert.assertFalse(Files.exists(resolverStatus));
        Assert.assertFalse(Files.exists(remoteRepos));
        Assert.assertTrue(Files.exists(validPom));
    }

    @Test
    public void discoversNestedBackendRootPomInMultiProjectWorkspaceWithoutAddingChildSubmodules() throws Exception {
        Path ws = tempFolder.newFolder("demo_bipv5_scan").toPath();
        Path beRoot = Files.createDirectories(ws.resolve("i-fi-demo-be"));
        Path beChild = Files.createDirectories(beRoot.resolve("demo-service"));
        Files.writeString(beRoot.resolve("pom.xml"), "<project/>", StandardCharsets.UTF_8);
        Files.writeString(beChild.resolve("pom.xml"), "<project/>", StandardCharsets.UTF_8);

        Path feDir = Files.createDirectories(ws.resolve("i-fi-demo-fe"));
        Files.writeString(feDir.resolve("package.json"), "{}", StandardCharsets.UTF_8);

        List<Path> discovered = BipMavenSettingsService.discoverRootPomFiles(ws, 4);
        Assert.assertEquals(1, discovered.size());
        Assert.assertEquals(beRoot.resolve("pom.xml"), discovered.get(0));

        BipProjectSettings.VsCodeYdsConfig vs = BipProjectSettings.parseVsCodeYdsJson(
                "{\"yds.workbenchUrl\":\"http://192.0.2.10\",\"yds.accessKey\":\"ak1\",\"yds.env\":\"dev\"}"
        );
        Assert.assertNotNull(vs);
        Assert.assertEquals("http://192.0.2.10", vs.getWorkbenchUrl());
        Assert.assertEquals("ak1", vs.getAccessKey());
    }

    @Test
    public void keepsCustomUserSettingsFileUntouchedAndClearsManagedCredentialsCleanly() throws Exception {
        Path ws = tempFolder.newFolder("custom-maven-ws").toPath();
        Path customSettings = Files.createDirectories(ws.resolve("config")).resolve("team-settings.xml");
        String originalCustomXml = """
                <!-- Team maintained settings -->
                <settings xmlns="http://maven.apache.org/SETTINGS/1.0.0"
                          xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                          xsi:schemaLocation="http://maven.apache.org/SETTINGS/1.0.0 http://maven.apache.org/xsd/settings-1.0.0.xsd">
                    <profiles>
                        <profile>
                            <id>team</id>
                            <repositories>
                                <repository>
                                    <id>team-http</id>
                                    <url>http://10.20.30.40/artifactory/repository/</url>
                                </repository>
                            </repositories>
                        </profile>
                    </profiles>
                </settings>
                """;
        Files.writeString(customSettings, originalCustomXml, StandardCharsets.UTF_8);

        Path managedTarget = ws.resolve(".yon-devtools/maven/settings.xml");
        BipMavenSettingsService.SanitizedRootSettings sanitized =
                BipMavenSettingsService.prepareUsableRootSettingsXml(customSettings, managedTarget);

        Assert.assertEquals(managedTarget, sanitized.getEffectiveSettingsPath());
        Assert.assertEquals(
                "Custom team-settings.xml must remain byte-for-byte unchanged",
                originalCustomXml,
                Files.readString(customSettings, StandardCharsets.UTF_8)
        );
        String managedContent = Files.readString(managedTarget, StandardCharsets.UTF_8);
        Assert.assertTrue(managedContent.contains("Team maintained settings"));
        Assert.assertTrue(managedContent.contains("SETTINGS/1.2.0"));
        Assert.assertTrue(managedContent.contains("maven-default-http-blocker"));

        // Verify managed credential sync scrubs jfrog password while leaving custom servers untouched
        Path managedCredFile = ws.resolve(".yon-devtools/maven/cred-settings.xml");
        String rendered = BipMavenSettingsService.renderSettingsXml("https://repo.yyrd.com", "alice", "s3cr3t");
        Files.writeString(managedCredFile, rendered, StandardCharsets.UTF_8);
        Assert.assertTrue(BipMavenSettingsService.syncCredentialsInManagedSettingsXml(managedCredFile, null, null));
        String afterClear = Files.readString(managedCredFile, StandardCharsets.UTF_8);
        Assert.assertFalse(afterClear.contains("s3cr3t"));
        Assert.assertFalse(afterClear.contains("<username>"));
        Assert.assertFalse(afterClear.contains("<password>"));
    }

    @Test
    public void updatesAndClearsCompactSingleLineXmlIgnoresCommentedIdAndPreserves0600Permissions() throws Exception {
        Path ws = tempFolder.newFolder("maven-dom-perms").toPath();

        // R4a: Compact single-line XML clearing and updating must leave zero stale or duplicate password elements
        String compactXml = "<settings xmlns=\"http://maven.apache.org/SETTINGS/1.2.0\"><servers><server><id>jfrog</id><username>old-u</username><password>old-p</password></server></servers></settings>";
        Path compactFile = ws.resolve("compact-settings.xml");
        Files.writeString(compactFile, compactXml, StandardCharsets.UTF_8);

        Assert.assertTrue(BipMavenSettingsService.syncCredentialsInManagedSettingsXml(compactFile, "new-u", "new-p"));
        String updatedCompact = Files.readString(compactFile, StandardCharsets.UTF_8);
        Assert.assertFalse(updatedCompact.contains("old-p"));
        Assert.assertTrue(updatedCompact.contains("<password>new-p</password>"));
        Assert.assertEquals("Must contain exactly one <password> element", 1, updatedCompact.split("<password>", -1).length - 1);

        Assert.assertTrue(BipMavenSettingsService.syncCredentialsInManagedSettingsXml(compactFile, null, null));
        String clearedCompact = Files.readString(compactFile, StandardCharsets.UTF_8);
        Assert.assertFalse(clearedCompact.contains("new-p"));
        Assert.assertFalse(clearedCompact.contains("<password>"));
        Assert.assertFalse(clearedCompact.contains("<username>"));

        // R4b: Commented <id>jfrog</id> inside another <server> MUST NEVER cause that server to be modified
        String commentedOtherXml = """
                <settings xmlns="http://maven.apache.org/SETTINGS/1.2.0">
                    <servers>
                        <server>
                            <!-- <id>jfrog</id> -->
                            <id>other</id>
                            <username>keep-other-u</username>
                            <password>keep-other-p</password>
                        </server>
                        <server>
                            <id>jfrog</id>
                            <username>jf-u</username>
                            <password>jf-p</password>
                        </server>
                    </servers>
                </settings>
                """;
        Path commentFile = ws.resolve("comment-settings.xml");
        Files.writeString(commentFile, commentedOtherXml, StandardCharsets.UTF_8);
        Assert.assertTrue(BipMavenSettingsService.syncCredentialsInManagedSettingsXml(commentFile, "", ""));
        String afterCommentSync = Files.readString(commentFile, StandardCharsets.UTF_8);
        Assert.assertTrue(afterCommentSync.contains("<username>keep-other-u</username>"));
        Assert.assertTrue(afterCommentSync.contains("<password>keep-other-p</password>"));
        Assert.assertFalse(afterCommentSync.contains("jf-p"));
        Assert.assertFalse(afterCommentSync.contains("jf-u"));

        // R5: POSIX 0600 permissions must be preserved/enforced after rotating or clearing credentials
        if (Files.getFileStore(ws).supportsFileAttributeView("posix")) {
            java.util.Set<java.nio.file.attribute.PosixFilePermission> mode0600 =
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------");
            Files.setPosixFilePermissions(compactFile, mode0600);
            Assert.assertTrue(BipMavenSettingsService.syncCredentialsInManagedSettingsXml(compactFile, "u2", "p2"));
            Assert.assertEquals(
                    "Rotating credentials must preserve 0600 permissions (never widen to 0644)",
                    mode0600,
                    Files.getPosixFilePermissions(compactFile)
            );
            Assert.assertTrue(BipMavenSettingsService.syncCredentialsInManagedSettingsXml(compactFile, null, null));
            Assert.assertEquals(mode0600, Files.getPosixFilePermissions(compactFile));
        }
    }
}
