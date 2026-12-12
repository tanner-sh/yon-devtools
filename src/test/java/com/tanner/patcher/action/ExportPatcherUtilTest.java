package com.tanner.patcher.action;

import com.intellij.openapi.module.Module;
import com.intellij.openapi.progress.EmptyProgressIndicator;
import com.intellij.openapi.util.io.FileUtil;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.testFramework.HeavyPlatformTestCase;
import com.intellij.testFramework.PsiTestUtil;
import com.tanner.base.BusinessException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipFile;

public class ExportPatcherUtilTest extends HeavyPlatformTestCase {

    public void testMissingPayloadLeavesNoArchiveOrStagingDirectory() throws Exception {
        Path moduleDir = Files.createTempDirectory("uap-patch-empty-mod");
        Path output = Files.createTempDirectory("uap-patch-test");
        try {
            Path ignoredFile = moduleDir.resolve("src/ignored.xml");
            Files.createDirectories(ignoredFile.getParent());
            Files.writeString(ignoredFile, "<ignored/>", StandardCharsets.UTF_8);

            Module mod = createModule("emptyPatchMod");
            VirtualFile rootVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(moduleDir);
            assertNotNull(rootVf);
            rootVf.refresh(false, true);
            PsiTestUtil.addContentRoot(mod, rootVf);

            VirtualFile ignored = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(ignoredFile);
            assertNotNull(ignored);

            ExportPatcherUtil exporter = new ExportPatcherUtil(getProject(),
                    new VirtualFile[]{ignored}, output.toString(), "test", false, "nccloud",
                    false, "project", false, false, false, "", "", "developer", "ncc");

            BusinessException error = org.junit.Assert.assertThrows(BusinessException.class,
                    () -> exporter.exportPatcher(new EmptyProgressIndicator()));
            assertEquals("没有可导出的补丁文件，请检查文件类型与目录", error.getMessage());
            assertFalse(Files.exists(exporter.getZipPath()));
            assertFalse(Files.exists(Path.of(exporter.getExportPath())));
            try (var outputs = Files.list(output)) {
                assertEquals(0L, outputs.count());
            }
        } finally {
            FileUtil.delete(moduleDir.toFile());
            FileUtil.delete(output.toFile());
        }
    }

    public void testStagesInSystemTempWithoutCreatingSubfolderInTargetDirectory() throws Exception {
        Path realModuleDir = Files.createTempDirectory("yon-patch-mod");
        Path output = Files.createTempDirectory("yon-patch-clean-out");
        try {
            Path xmlFile = realModuleDir.resolve("comp/src/client/yyconfig/modules/demo/action.xml");
            Files.createDirectories(xmlFile.getParent());
            Files.writeString(
                    xmlFile,
                    "<actions><action><name>demo.action</name><clazz>com.demo.Act</clazz></action></actions>",
                    StandardCharsets.UTF_8
            );
            Module mod = createModule("patchMod");
            VirtualFile moduleRootVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(realModuleDir);
            assertNotNull(moduleRootVf);
            moduleRootVf.refresh(false, true);
            PsiTestUtil.addContentRoot(mod, moduleRootVf);

            VirtualFile authXmlVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(xmlFile);
            assertNotNull(authXmlVf);

            ExportPatcherUtil exporter = new ExportPatcherUtil(getProject(),
                    new VirtualFile[]{authXmlVf}, output.toString(), "fix01", false, "nccloud",
                    true, "proj", false, false, false, "desc", "cfg", "dev", "ncc2105");

            exporter.exportPatcher(new EmptyProgressIndicator());
            Path zipPath = exporter.getZipPath();
            assertTrue(Files.isRegularFile(zipPath));
            try (var children = Files.list(output)) {
                assertEquals(1L, children.count());
            }
            assertFalse(Files.exists(Path.of(exporter.getExportPath())));
            try (ZipFile zf = new ZipFile(zipPath.toFile())) {
                assertNotNull(zf.getEntry("README.md"));
                assertNotNull(zf.getEntry("replacement/hotwebs/nccloud/WEB-INF/extend/yyconfig/modules/demo/action.xml"));
            }
        } finally {
            FileUtil.delete(realModuleDir.toFile());
            FileUtil.delete(output.toFile());
        }
    }

    public void testCollectsJavaFilesRecursivelyFromSelectedSourceDirectories() throws Exception {
        Path modDir = Files.createTempDirectory("yon-patch-collect-java");
        try {
            Path pubJava = modDir.resolve("sec/src/public/nc/vo/sec/DemoVO.java");
            Path privJava = modDir.resolve("sec/src/private/nc/impl/sec/DemoImpl.java");
            Path xmlOnly = modDir.resolve("sec/META-INF/sec.upm");
            Files.createDirectories(pubJava.getParent());
            Files.createDirectories(privJava.getParent());
            Files.createDirectories(xmlOnly.getParent());
            Files.writeString(pubJava, "package nc.vo.sec; public class DemoVO {}", StandardCharsets.UTF_8);
            Files.writeString(privJava, "package nc.impl.sec; public class DemoImpl {}", StandardCharsets.UTF_8);
            Files.writeString(xmlOnly, "<module name=\"sec\"/>", StandardCharsets.UTF_8);

            VirtualFile rootVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(modDir);
            assertNotNull(rootVf);
            rootVf.refresh(false, true);

            VirtualFile pubDirVf = rootVf.findFileByRelativePath("sec/src/public");
            VirtualFile privDirVf = rootVf.findFileByRelativePath("sec/src/private");
            assertNotNull(pubDirVf);
            assertNotNull(privDirVf);

            List<VirtualFile> collected = PatcherDialog.collectJavaFilesToCompile(
                    new VirtualFile[]{privDirVf, pubDirVf}
            );
            assertEquals(2, collected.size());
        } finally {
            FileUtil.delete(modDir.toFile());
        }
    }

    public void testExportsJavaClassesWhenWorkspaceLivesInsideParentSrcDirectory() throws Exception {
        Path outerRoot = Files.createTempDirectory("yon-parent-src-root");
        Path output = Files.createTempDirectory("yon-parent-src-out");
        try {
            // Workspace lives inside `<outerRoot>/src/ncc-workspace/arap`!
            Path moduleDir = Files.createDirectories(outerRoot.resolve("src/ncc-workspace/arap"));
            Files.writeString(
                    Files.createDirectories(moduleDir.resolve("META-INF")).resolve("module.xml"),
                    "<module name=\"arap\"/>",
                    StandardCharsets.UTF_8
            );
            Path javaFile = moduleDir.resolve("cmp/src/public/nc/vo/arap/BillVO.java");
            Files.createDirectories(javaFile.getParent());
            Files.writeString(javaFile, "package nc.vo.arap; public class BillVO {}", StandardCharsets.UTF_8);

            Path actionXml = moduleDir.resolve("cmp/src/client/yyconfig/modules/arap/action.xml");
            Files.createDirectories(actionXml.getParent());
            Files.writeString(
                    actionXml,
                    "<actions><action><name>arap.query</name><clazz>nccloud.web.arap.QueryAction</clazz></action></actions>",
                    StandardCharsets.UTF_8
            );
            Path beansXml = moduleDir.resolve("cmp/src/client/nc/ui/arap/bill_config.xml");
            Files.createDirectories(beansXml.getParent());
            Files.writeString(beansXml, "<beans/>", StandardCharsets.UTF_8);
            Path mapperXml = moduleDir.resolve("src/main/resources/mapper/arap/BillMapper.xml");
            Files.createDirectories(mapperXml.getParent());
            Files.writeString(mapperXml, "<mapper namespace=\"nc.mapper.BillMapper\"/>", StandardCharsets.UTF_8);

            Path compilerOutDir = Files.createDirectories(outerRoot.resolve("out/production/arap"));
            Path compiledClass = compilerOutDir.resolve("nc/vo/arap/BillVO.class");
            Files.createDirectories(compiledClass.getParent());
            Files.writeString(compiledClass, "compiled-bytecode", StandardCharsets.UTF_8);
            // Ensure class mtime >= java mtime
            Files.setLastModifiedTime(compiledClass, Files.getLastModifiedTime(javaFile));

            Module mod = createModule("arapSrcAncestorMod");
            VirtualFile modRootVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(moduleDir);
            VirtualFile outDirVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(compilerOutDir);
            assertNotNull(modRootVf);
            assertNotNull(outDirVf);
            modRootVf.refresh(false, true);
            outDirVf.refresh(false, true);

            PsiTestUtil.addContentRoot(mod, modRootVf);
            VirtualFile pubSrcVf = modRootVf.findFileByRelativePath("cmp/src/public");
            assertNotNull(pubSrcVf);
            PsiTestUtil.addSourceRoot(mod, pubSrcVf);
            PsiTestUtil.setCompilerOutputPath(mod, outDirVf.getUrl(), false);

            VirtualFile javaVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(javaFile);
            VirtualFile actionXmlVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(actionXml);
            VirtualFile beansXmlVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(beansXml);
            VirtualFile mapperXmlVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(mapperXml);
            assertNotNull(javaVf);
            assertNotNull(actionXmlVf);
            assertNotNull(beansXmlVf);
            assertNotNull(mapperXmlVf);

            ExportPatcherUtil exporter = new ExportPatcherUtil(
                    getProject(),
                    new VirtualFile[]{javaVf, actionXmlVf, beansXmlVf, mapperXmlVf},
                    output.toString(),
                    "srcparent",
                    true,
                    "nccloud",
                    false,
                    "proj",
                    false,
                    false,
                    false,
                    "desc",
                    "cfg",
                    "dev",
                    "ncc2105"
            );
            var mappings = exporter.preview(new EmptyProgressIndicator());
            assertFalse(Files.exists(exporter.getZipPath()));
            assertTrue(mappings.size() >= 5);
            var mtime = Files.getLastModifiedTime(compiledClass);
            Files.setLastModifiedTime(compiledClass, java.nio.file.attribute.FileTime.fromMillis(1000));
            assertTrue(exporter.preview(new EmptyProgressIndicator()).stream()
                    .anyMatch(row -> "编译产物过期".equals(row.getProblem())));
            Path hidden = compiledClass.resolveSibling("BillVO.tmp");
            Files.move(compiledClass, hidden);
            assertTrue(exporter.preview(new EmptyProgressIndicator()).stream()
                    .anyMatch(row -> "缺少编译产物".equals(row.getProblem())));
            Files.move(hidden, compiledClass);
            Files.setLastModifiedTime(compiledClass, mtime);
            exporter.exportPatcher(new EmptyProgressIndicator());

            try (ZipFile zf = new ZipFile(exporter.getZipPath().toFile())) {
                for (var row : mappings) {
                    assertNull(row.getProblem());
                    assertNotNull(row.getTarget(), zf.getEntry(row.getTarget().replace('\\', '/')));
                }
                assertNotNull(
                        "Java class under parent /src/ workspace must be exported",
                        zf.getEntry("replacement/modules/arap/classes/nc/vo/arap/BillVO.class")
                );
                assertNotNull(
                        "Java source under parent /src/ workspace must be exported when srcFlag=true",
                        zf.getEntry("replacement/modules/arap/classes/nc/vo/arap/BillVO.java")
                );
                assertNotNull(
                        "Auth <actions> XML under parent /src/ workspace must be exported to exact extend path",
                        zf.getEntry("replacement/hotwebs/nccloud/WEB-INF/extend/yyconfig/modules/arap/action.xml")
                );
                assertNotNull(
                        "Client <beans> XML under parent /src/ workspace must be exported to exact client classes path",
                        zf.getEntry("replacement/modules/arap/client/classes/nc/ui/arap/bill_config.xml")
                );
                assertNotNull(
                        "<mapper> XML under parent /src/ workspace must be exported to exact mapper path",
                        zf.getEntry("nccloud/WEB-INF/classes/mapper/arap/BillMapper.xml")
                );
                var metaEntry = zf.getEntry("packmetadata.xml");
                assertNotNull(metaEntry);
                String packMeta = new String(zf.getInputStream(metaEntry).readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(
                        "packmetadata.xml must record nc.vo.arap.BillVO: " + packMeta,
                        packMeta.contains("nc.vo.arap.BillVO")
                );
            }
        } finally {
            FileUtil.delete(outerRoot.toFile());
            FileUtil.delete(output.toFile());
        }
    }

    public void testExcludesTestResourceMappersAndRejectsConflictingDuplicatePatchTargets() throws Exception {
        Path modDir = Files.createTempDirectory("yon-patch-testres-mod");
        Path output = Files.createTempDirectory("yon-patch-testres-out");
        try {
            // 1. Recursive export of `src/` excludes `src/test/resources/mapper/...` so test Mapper never overwrites prod Mapper
            Path prodMapper = modDir.resolve("src/main/resources/mapper/demo/OrderMapper.xml");
            Path testMapper = modDir.resolve("src/test/resources/mapper/demo/OrderMapper.xml");
            Files.createDirectories(prodMapper.getParent());
            Files.createDirectories(testMapper.getParent());
            Files.writeString(prodMapper, "<mapper namespace=\"prod.OrderMapper\"/>", StandardCharsets.UTF_8);
            Files.writeString(testMapper, "<mapper namespace=\"test.OrderMapper\"/>", StandardCharsets.UTF_8);

            Module mod = createModule("mapperFilterMod");
            VirtualFile modRootVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(modDir);
            assertNotNull(modRootVf);
            modRootVf.refresh(false, true);
            PsiTestUtil.addContentRoot(mod, modRootVf);
            VirtualFile mainResVf = modRootVf.findFileByRelativePath("src/main/resources");
            VirtualFile testResVf = modRootVf.findFileByRelativePath("src/test/resources");
            assertNotNull(mainResVf);
            assertNotNull(testResVf);
            PsiTestUtil.addSourceRoot(mod, mainResVf, org.jetbrains.jps.model.java.JavaResourceRootType.RESOURCE);
            PsiTestUtil.addSourceRoot(mod, testResVf, org.jetbrains.jps.model.java.JavaResourceRootType.TEST_RESOURCE);

            VirtualFile srcDirVf = modRootVf.findFileByRelativePath("src");
            assertNotNull(srcDirVf);

            ExportPatcherUtil exporter = new ExportPatcherUtil(
                    getProject(),
                    new VirtualFile[]{srcDirVf},
                    output.toString(),
                    "notestres",
                    false,
                    "nccloud",
                    true,
                    "proj",
                    false,
                    false,
                    false,
                    "",
                    "",
                    "dev",
                    "ncc2105"
            );
            exporter.exportPatcher(new EmptyProgressIndicator());
            try (ZipFile zf = new ZipFile(exporter.getZipPath().toFile())) {
                var entry = zf.getEntry("nccloud/WEB-INF/classes/mapper/demo/OrderMapper.xml");
                assertNotNull(entry);
                String xml = new String(zf.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8);
                assertTrue("Production Mapper must win without test Mapper collision: " + xml, xml.contains("prod.OrderMapper"));
            }

            // 2. Two distinct production components mapping to the exact same target path MUST fail with a clear conflict error
            Files.writeString(
                    Files.createDirectories(modDir.resolve("META-INF")).resolve("module.xml"),
                    "<module name=\"demo\"/>",
                    StandardCharsets.UTF_8
            );
            Path dupA = modDir.resolve("compA/src/client/yyconfig/modules/demo/dup_action.xml");
            Path dupB = modDir.resolve("compB/src/client/yyconfig/modules/demo/dup_action.xml");
            Files.createDirectories(dupA.getParent());
            Files.createDirectories(dupB.getParent());
            Files.writeString(dupA, "<actions><action><name>a</name><clazz>c.A</clazz></action></actions>", StandardCharsets.UTF_8);
            Files.writeString(dupB, "<actions><action><name>b</name><clazz>c.B</clazz></action></actions>", StandardCharsets.UTF_8);
            modRootVf.refresh(false, true);

            VirtualFile dupAVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(dupA);
            VirtualFile dupBVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(dupB);
            assertNotNull(dupAVf);
            assertNotNull(dupBVf);

            ExportPatcherUtil conflictExporter = new ExportPatcherUtil(
                    getProject(),
                    new VirtualFile[]{dupAVf, dupBVf},
                    output.toString(),
                    "conflict",
                    false,
                    "nccloud",
                    true,
                    "proj",
                    false,
                    false,
                    false,
                    "",
                    "",
                    "dev",
                    "ncc2105"
            );
            assertTrue(conflictExporter.preview(new EmptyProgressIndicator()).stream()
                    .anyMatch(row -> row.getProblem() != null && row.getProblem().contains("冲突")));
            assertFalse(Files.exists(conflictExporter.getZipPath()));
            BusinessException conflictErr = org.junit.Assert.assertThrows(
                    BusinessException.class,
                    () -> conflictExporter.exportPatcher(new EmptyProgressIndicator())
            );
            assertTrue(conflictErr.getMessage().contains("冲突"));

            // 3. .upm / .rest / .bmf / .bpf / OpenAPI .md inside test resource roots MUST ALSO be excluded from patches!
            Path prodUpm = modDir.resolve("src/main/resources/META-INF/prod_service.upm");
            Path testUpm = modDir.resolve("src/test/resources/META-INF/test_only_mock.upm");
            Path testBmf = modDir.resolve("src/test/resources/METADATA/test_only_entity.bmf");
            Path testRest = modDir.resolve("src/test/resources/META-INF/test_only.rest");
            Files.createDirectories(prodUpm.getParent());
            Files.createDirectories(testUpm.getParent());
            Files.createDirectories(testBmf.getParent());
            Files.writeString(prodUpm, "<module/>", StandardCharsets.UTF_8);
            Files.writeString(testUpm, "<module/>", StandardCharsets.UTF_8);
            Files.writeString(testBmf, "<component/>", StandardCharsets.UTF_8);
            Files.writeString(testRest, "<rest/>", StandardCharsets.UTF_8);
            modRootVf.refresh(false, true);

            ExportPatcherUtil nonJavaTestFilterExporter = new ExportPatcherUtil(
                    getProject(),
                    new VirtualFile[]{srcDirVf},
                    output.toString(),
                    "notestupm",
                    false,
                    "nccloud",
                    false,
                    "proj",
                    false,
                    false,
                    false,
                    "",
                    "",
                    "dev",
                    "ncc2105"
            );
            nonJavaTestFilterExporter.exportPatcher(new EmptyProgressIndicator());
            try (ZipFile zf = new ZipFile(nonJavaTestFilterExporter.getZipPath().toFile())) {
                assertNotNull(zf.getEntry("replacement/modules/demo/META-INF/prod_service.upm"));
                org.junit.Assert.assertNull("Test .upm must never enter UAP patch",
                        zf.getEntry("replacement/modules/demo/META-INF/test_only_mock.upm"));
                org.junit.Assert.assertNull("Test .bmf must never enter UAP patch",
                        zf.getEntry("replacement/modules/demo/METADATA/test_only_entity.bmf"));
                org.junit.Assert.assertNull("Test .rest must never enter UAP patch",
                        zf.getEntry("replacement/modules/demo/META-INF/test_only.rest"));
            }

            // Explicitly selecting a test .upm file must fail explicitly rather than producing an empty or polluted patch
            VirtualFile testUpmVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(testUpm);
            assertNotNull(testUpmVf);
            ExportPatcherUtil explicitTestUpmExporter = new ExportPatcherUtil(
                    getProject(),
                    new VirtualFile[]{testUpmVf},
                    output.toString(),
                    "explicittestupm",
                    false,
                    "nccloud",
                    false,
                    "proj",
                    false,
                    false,
                    false,
                    "",
                    "",
                    "dev",
                    "ncc2105"
            );
            org.junit.Assert.assertThrows(
                    BusinessException.class,
                    () -> explicitTestUpmExporter.exportPatcher(new EmptyProgressIndicator())
            );
        } finally {
            FileUtil.delete(modDir.toFile());
            FileUtil.delete(output.toFile());
        }
    }

    public void testExportsClassicMavenModuleFromModuleRootAndExcludesTestJavaFromAutoCompile() throws Exception {
        Path mavenModDir = Files.createTempDirectory("yon-patch-maven-root");
        Path output = Files.createTempDirectory("yon-patch-maven-out");
        try {
            // Classic Maven layout: pom.xml at module root, no component.xml, META-INF/module.xml,
            // src/main/java, src/main/resources, target/classes (compiled copy), and broken src/test/java
            Files.writeString(mavenModDir.resolve("pom.xml"), "<project><artifactId>arap-ext</artifactId></project>", StandardCharsets.UTF_8);
            Files.writeString(
                    Files.createDirectories(mavenModDir.resolve("META-INF")).resolve("module.xml"),
                    "<module name=\"arap\"/>",
                    StandardCharsets.UTF_8
            );
            Path prodJava = mavenModDir.resolve("src/main/java/nc/vo/arap/MavenRootVO.java");
            Files.createDirectories(prodJava.getParent());
            Files.writeString(prodJava, "package nc.vo.arap; public class MavenRootVO {}", StandardCharsets.UTF_8);

            Path brokenTestJava = mavenModDir.resolve("src/test/java/nc/vo/arap/BrokenTest.java");
            Files.createDirectories(brokenTestJava.getParent());
            Files.writeString(brokenTestJava, "THIS WILL NOT COMPILE", StandardCharsets.UTF_8);

            Path prodUpm = mavenModDir.resolve("src/main/resources/META-INF/maven_root.upm");
            Files.createDirectories(prodUpm.getParent());
            Files.writeString(prodUpm, "<module/>", StandardCharsets.UTF_8);

            // Simulate Maven target/classes containing compiled class AND copied resource .upm (must not collide!)
            Path targetClasses = Files.createDirectories(mavenModDir.resolve("target/classes"));
            Path compiledClass = targetClasses.resolve("nc/vo/arap/MavenRootVO.class");
            Files.createDirectories(compiledClass.getParent());
            Files.writeString(compiledClass, "bytecode", StandardCharsets.UTF_8);
            Files.setLastModifiedTime(compiledClass, Files.getLastModifiedTime(prodJava));
            Path copiedTargetUpm = targetClasses.resolve("META-INF/maven_root.upm");
            Files.createDirectories(copiedTargetUpm.getParent());
            Files.writeString(copiedTargetUpm, "<module/>", StandardCharsets.UTF_8);

            Module mavenMod = createModule("classicMavenRootMod");
            VirtualFile modRootVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(mavenModDir);
            VirtualFile targetClassesVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(targetClasses);
            assertNotNull(modRootVf);
            assertNotNull(targetClassesVf);
            modRootVf.refresh(false, true);

            PsiTestUtil.addContentRoot(mavenMod, modRootVf);
            PsiTestUtil.addSourceRoot(mavenMod, modRootVf.findFileByRelativePath("src/main/java"), false);
            PsiTestUtil.addSourceRoot(mavenMod, modRootVf.findFileByRelativePath("src/test/java"), true);
            PsiTestUtil.addSourceRoot(mavenMod, modRootVf.findFileByRelativePath("src/main/resources"),
                    org.jetbrains.jps.model.java.JavaResourceRootType.RESOURCE);
            PsiTestUtil.setCompilerOutputPath(mavenMod, targetClassesVf.getUrl(), false);

            // 1. Auto-compile Java collector from module root includes ONLY production Java, skipping test Java & target/
            java.util.List<VirtualFile> toCompile = PatcherDialog.collectJavaFilesToCompile(
                    new VirtualFile[]{modRootVf}, getProject()
            );
            assertEquals(1, toCompile.size());
            assertEquals("MavenRootVO.java", toCompile.get(0).getName());

            // 2. Exporting directly with the Maven module root selected collects production class + resource cleanly!
            ExportPatcherUtil rootExporter = new ExportPatcherUtil(
                    getProject(),
                    new VirtualFile[]{modRootVf},
                    output.toString(),
                    "mavenroot",
                    true,
                    "nccloud",
                    false,
                    "proj",
                    false,
                    false,
                    false,
                    "",
                    "",
                    "dev",
                    "ncc2105"
            );
            rootExporter.exportPatcher(new EmptyProgressIndicator());
            try (ZipFile zf = new ZipFile(rootExporter.getZipPath().toFile())) {
                assertNotNull("Selecting Maven module root must export compiled Java class",
                        zf.getEntry("replacement/modules/arap/classes/nc/vo/arap/MavenRootVO.class"));
                assertNotNull("Selecting Maven module root must export resource .upm without target/ duplicate conflict",
                        zf.getEntry("replacement/modules/arap/META-INF/maven_root.upm"));
            }

            // 3. Pure classic Maven Web module WITHOUT META-INF/module.xml also exports from module root!
            Files.deleteIfExists(mavenModDir.resolve("META-INF/module.xml"));
            Files.deleteIfExists(prodUpm);
            Path mapperXml = mavenModDir.resolve("src/main/resources/mapper/arap/MavenMapper.xml");
            Files.createDirectories(mapperXml.getParent());
            Files.writeString(mapperXml, "<mapper namespace=\"nc.mapper.MavenMapper\"/>", StandardCharsets.UTF_8);
            modRootVf.refresh(false, true);

            ExportPatcherUtil pureMavenExporter = new ExportPatcherUtil(
                    getProject(),
                    new VirtualFile[]{modRootVf},
                    output.toString(),
                    "puremavenroot",
                    false,
                    "nccloud",
                    true,
                    "proj",
                    false,
                    false,
                    false,
                    "",
                    "",
                    "dev",
                    "ncc2105"
            );
            pureMavenExporter.exportPatcher(new EmptyProgressIndicator());
            try (ZipFile zf = new ZipFile(pureMavenExporter.getZipPath().toFile())) {
                assertNotNull(zf.getEntry("nccloud/WEB-INF/classes/nc/vo/arap/MavenRootVO.class"));
                assertNotNull(zf.getEntry("nccloud/WEB-INF/classes/mapper/arap/MavenMapper.xml"));
            }
        } finally {
            FileUtil.delete(mavenModDir.toFile());
            FileUtil.delete(output.toFile());
        }
    }

    public void testExportsPatchFromPooledBackgroundThreadAndIncludesSqlDocsScriptsPackages() throws Exception {
        Path modDir = Files.createTempDirectory("yon-patch-bg-sqlpkg");
        Path output = Files.createTempDirectory("yon-patch-bg-out");
        try {
            Path sqlJava = modDir.resolve("src/main/java/example/sql/Query.java");
            Path docsJava = modDir.resolve("src/main/java/example/docs/DocHelper.java");
            Path scriptsJava = modDir.resolve("src/main/java/example/scripts/ScriptRunner.java");
            Path svcJava = modDir.resolve("src/main/java/example/service/Service.java");
            Path testJava = modDir.resolve("src/test/java/example/sql/QueryTest.java");
            // Workspace-level ignored dirs (outside src/) must still be excluded
            Path rootSql = modDir.resolve("sql/init.sql");
            Path rootDocs = modDir.resolve("docs/notes.md");

            for (Path p : List.of(sqlJava, docsJava, scriptsJava, svcJava, testJava, rootSql, rootDocs)) {
                Files.createDirectories(p.getParent());
            }
            Files.writeString(sqlJava, "package example.sql; public class Query {}", StandardCharsets.UTF_8);
            Files.writeString(docsJava, "package example.docs; public class DocHelper {}", StandardCharsets.UTF_8);
            Files.writeString(scriptsJava, "package example.scripts; public class ScriptRunner {}", StandardCharsets.UTF_8);
            Files.writeString(svcJava, "package example.service; public class Service {}", StandardCharsets.UTF_8);
            Files.writeString(testJava, "package example.sql; public class QueryTest {}", StandardCharsets.UTF_8);
            Files.writeString(rootSql, "SELECT 1;", StandardCharsets.UTF_8);
            Files.writeString(rootDocs, "# notes", StandardCharsets.UTF_8);

            Path outDir = Files.createDirectories(modDir.resolve("target/classes"));
            for (String rel : List.of(
                    "example/sql/Query.class",
                    "example/docs/DocHelper.class",
                    "example/scripts/ScriptRunner.class",
                    "example/service/Service.class",
                    "example/sql/QueryTest.class"
            )) {
                Path cls = outDir.resolve(rel);
                Files.createDirectories(cls.getParent());
                Files.writeString(cls, "bytecode-" + rel, StandardCharsets.UTF_8);
            }
            // Ensure class mtime >= java mtime
            var now = java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 2000L);
            for (String rel : List.of(
                    "example/sql/Query.class",
                    "example/docs/DocHelper.class",
                    "example/scripts/ScriptRunner.class",
                    "example/service/Service.class"
            )) {
                Files.setLastModifiedTime(outDir.resolve(rel), now);
            }

            Module mod = createModule("bgSqlPkgMod");
            VirtualFile modRootVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(modDir);
            assertNotNull(modRootVf);
            modRootVf.refresh(false, true);
            PsiTestUtil.addContentRoot(mod, modRootVf);
            VirtualFile prodSrcVf = modRootVf.findFileByRelativePath("src/main/java");
            VirtualFile testSrcVf = modRootVf.findFileByRelativePath("src/test/java");
            VirtualFile outDirVf = modRootVf.findFileByRelativePath("target/classes");
            assertNotNull(prodSrcVf);
            assertNotNull(testSrcVf);
            assertNotNull(outDirVf);
            PsiTestUtil.addSourceRoot(mod, prodSrcVf, false);
            PsiTestUtil.addSourceRoot(mod, testSrcVf, true);
            PsiTestUtil.setCompilerOutputPath(mod, outDirVf.getUrl(), false);

            // P1-09: Compile collection from module root must include sql/docs/scripts/service and exclude test
            List<VirtualFile> toCompile = PatcherDialog.collectJavaFilesToCompile(
                    new VirtualFile[]{modRootVf}, getProject()
            );
            List<String> compileNames = toCompile.stream().map(VirtualFile::getName).sorted().toList();
            assertEquals(List.of("DocHelper.java", "Query.java", "ScriptRunner.java", "Service.java"), compileNames);

            // P1-08 + P1-09: Exporting from a pooled background thread (NO read lock held) must succeed cleanly!
            ExportPatcherUtil exporter = new ExportPatcherUtil(
                    getProject(),
                    new VirtualFile[]{modRootVf},
                    output.toString(),
                    "bgsqlpkg",
                    false,
                    "nccloud",
                    true,
                    "proj",
                    false,
                    false,
                    false,
                    "",
                    "",
                    "dev",
                    "ncc2105"
            );
            java.util.concurrent.Future<?> future = com.intellij.openapi.application.ApplicationManager.getApplication()
                    .executeOnPooledThread(() -> {
                        try {
                            exporter.exportPatcher(new EmptyProgressIndicator());
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    });
            future.get(30, java.util.concurrent.TimeUnit.SECONDS);

            try (ZipFile zf = new ZipFile(exporter.getZipPath().toFile())) {
                assertNotNull("sql package class must be exported", zf.getEntry("nccloud/WEB-INF/classes/example/sql/Query.class"));
                assertNotNull("docs package class must be exported", zf.getEntry("nccloud/WEB-INF/classes/example/docs/DocHelper.class"));
                assertNotNull("scripts package class must be exported", zf.getEntry("nccloud/WEB-INF/classes/example/scripts/ScriptRunner.class"));
                assertNotNull("service package class must be exported", zf.getEntry("nccloud/WEB-INF/classes/example/service/Service.class"));
                assertNull("test class must NOT be exported", zf.getEntry("nccloud/WEB-INF/classes/example/sql/QueryTest.class"));
            }
        } finally {
            FileUtil.delete(modDir.toFile());
            FileUtil.delete(output.toFile());
        }
    }

    public void testAlternateWebAppGeneratesInstallPatchAndPackMetadataAndRejectsUnsupportedCloudFormat() throws Exception {
        Path realModuleDir = Files.createTempDirectory("yon-alt-app-mod");
        Path output = Files.createTempDirectory("yon-alt-app-out");
        try {
            Path xmlFile = realModuleDir.resolve("comp/src/client/yyconfig/modules/demo/action.xml");
            Files.createDirectories(xmlFile.getParent());
            Files.writeString(
                    xmlFile,
                    "<actions><action><name>demo.action</name><clazz>com.demo.Act</clazz></action></actions>",
                    StandardCharsets.UTF_8
            );
            Module mod = createModule("altAppPatchMod");
            VirtualFile moduleRootVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(realModuleDir);
            assertNotNull(moduleRootVf);
            moduleRootVf.refresh(false, true);
            PsiTestUtil.addContentRoot(mod, moduleRootVf);

            VirtualFile authXmlVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(xmlFile);
            assertNotNull(authXmlVf);

            // 1. Alternate web app nccloud1 must generate installpatch.xml & packmetadata.xml cleanly
            ExportPatcherUtil exporter = new ExportPatcherUtil(
                    getProject(),
                    new VirtualFile[]{authXmlVf},
                    output.toString(),
                    "fixAlt01",
                    false,
                    "nccloud1",
                    true,
                    "proj",
                    false,
                    false,
                    false,
                    "desc",
                    "cfg",
                    "dev",
                    "ncc2105"
            );
            exporter.exportPatcher(new EmptyProgressIndicator());
            try (ZipFile zf = new ZipFile(exporter.getZipPath().toFile())) {
                assertNotNull(zf.getEntry("README.md"));
                assertNotNull("nccloud1 patch must include installpatch.xml", zf.getEntry("installpatch.xml"));
                assertNotNull("nccloud1 patch must include packmetadata.xml", zf.getEntry("packmetadata.xml"));
                assertNotNull(zf.getEntry("replacement/hotwebs/nccloud1/WEB-INF/extend/yyconfig/modules/demo/action.xml"));
                String metadata = new String(zf.getInputStream(zf.getEntry("packmetadata.xml")).readAllBytes(), StandardCharsets.UTF_8);
                assertTrue("packmetadata.xml must record nccloud1: " + metadata, metadata.contains("nccloud1"));
            }

            // 2. Unsupported custom cloud app name without explicit packType fails fast
            org.junit.Assert.assertThrows(BusinessException.class, () -> new ExportPatcherUtil(
                    getProject(),
                    new VirtualFile[]{authXmlVf},
                    output.toString(),
                    "fixUnknown",
                    false,
                    "unknown_app",
                    true,
                    "proj",
                    false,
                    false,
                    false,
                    "desc",
                    "cfg",
                    "dev",
                    "ncc2105"
            ));
        } finally {
            FileUtil.delete(realModuleDir.toFile());
            FileUtil.delete(output.toFile());
        }
    }
}
