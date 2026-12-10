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
}
