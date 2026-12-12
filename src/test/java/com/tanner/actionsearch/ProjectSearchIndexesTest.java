package com.tanner.actionsearch;

import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.vfs.VfsUtil;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;

public class ProjectSearchIndexesTest extends BasePlatformTestCase {
    public void testVfsEditRefreshesSearchOnNextKeystroke() throws Exception {
        var indexes = getProject().getService(ProjectSearchIndexes.class);
        var home = Files.createTempDirectory("action-index-home");
        try {
            var dir = Files.createDirectories(home.resolve("yyconfig/modules/m/action"));
            var xml = Files.writeString(dir.resolve("demo.xml"), "<actions><action name='demo' label='Old'/></actions>");
            var file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(xml);
            assertNotNull(file);
            var root = home.toString();
            var first = indexes.getActions().load(home.toString(), null, root, null);
            assertEquals("Old", first.get(0).getLabel());
            WriteCommandAction.runWriteCommandAction(getProject(), () -> {
                try {
                    VfsUtil.saveText(file, "<actions><action name='demo' label='New'/></actions>");
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            assertEquals("New", indexes.getActions().load(home.toString(), null, root, null).get(0).getLabel());
        } finally {
            indexes.clear();
            com.intellij.openapi.util.io.FileUtil.delete(home.toFile());
        }
    }
}
