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
            assertNotNull(javaVf);

            ExportPatcherUtil exporter = new ExportPatcherUtil(
                    getProject(),
                    new VirtualFile[]{javaVf},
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
            exporter.exportPatcher(new EmptyProgressIndicator());

            try (ZipFile zf = new ZipFile(exporter.getZipPath().toFile())) {
                assertNotNull(
                        "Java class under parent /src/ workspace must be exported",
                        zf.getEntry("replacement/modules/arap/classes/nc/vo/arap/BillVO.class")
                );
                assertNotNull(
                        "Java source under parent /src/ workspace must be exported when srcFlag=true",
                        zf.getEntry("replacement/modules/arap/classes/nc/vo/arap/BillVO.java")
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
}
