package com.tanner.patcher.action;

import com.intellij.openapi.progress.EmptyProgressIndicator;
import com.intellij.openapi.util.io.FileUtil;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.tanner.base.BusinessException;

import java.nio.file.Files;
import java.nio.file.Path;

public class ExportPatcherUtilTest extends BasePlatformTestCase {

    public void testMissingPayloadLeavesNoArchiveOrStagingDirectory() throws Exception {
        Path output = Files.createTempDirectory("uap-patch-test");
        try {
            VirtualFile ignored = myFixture.addFileToProject("src/ignored.xml", "<ignored/>")
                    .getVirtualFile();
            ExportPatcherUtil exporter = new ExportPatcherUtil(getProject(),
                    new VirtualFile[]{ignored}, output.toString(), "test", false, "nccloud",
                    false, "project", false, false, false, "", "", "developer", "ncc");

            BusinessException error = org.junit.Assert.assertThrows(BusinessException.class,
                    () -> exporter.exportPatcher(new EmptyProgressIndicator()));
            assertEquals("没有可导出的补丁文件，请检查文件类型与目录", error.getMessage());
            assertFalse(Files.exists(exporter.getZipPath()));
            try (var outputs = Files.list(output)) {
                assertEquals(0L, outputs.count());
            }
        } finally {
            FileUtil.delete(output.toFile());
        }
    }
}
