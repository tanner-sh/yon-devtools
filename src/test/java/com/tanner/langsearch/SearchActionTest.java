package com.tanner.langsearch;

import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.jar.JarOutputStream;
import java.util.jar.JarEntry;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.Assert.assertEquals;

public class SearchActionTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void cacheSurvivesSequentialScansBeyond512JarsAndRespectsBudget() throws Exception {
        var root = tmp.newFolder().toPath();
        var dir = Files.createDirectory(root.resolve("langlib"));
        var template = root.resolve("template.jar");
        try (var jar = new JarOutputStream(Files.newOutputStream(template))) {
            jar.putNextEntry(new JarEntry("demo.properties"));
            jar.write("label=hello".getBytes(StandardCharsets.UTF_8));
        }
        for (int i = 0; i < 513; i++) Files.copy(template, dir.resolve(i + ".jar"));
        var index = new SearchAction.Index();
        var warnings = new ArrayList<String>();
        for (int n = 0; n < 2; n++) {
            assertEquals(513, index.scanLanguageJars(root.toString(), "hello", null, warnings).size());
            assertEquals(513, index.cachedJarCount());
        }
        index.invalidate(java.util.Set.of(dir.resolve("0.jar").toString().replace('\\', '/')));
        assertEquals(512, index.cachedJarCount());
        var small = new SearchAction.Index(1);
        assertEquals(513, small.scanLanguageJars(root.toString(), "hello", null, warnings).size());
        assertEquals(0, small.cachedJarCount());
        index.scanLanguageJars(tmp.newFolder().getPath(), "hello", null, warnings);
        assertEquals(0, index.cachedJarCount());
        assertEquals(List.of(), warnings);
    }

    @Test
    public void searchesUtf16Utf8AndGb18030LanguageFiles() {
        assertMatch("name=中文\n", StandardCharsets.UTF_16BE);
        assertMatch("name=中文\n", StandardCharsets.UTF_8);
        assertMatch("name=中文\n", Charset.forName("GB18030"));
    }

    private void assertMatch(String text, Charset charset) {
        List<SearchAction.LineMatch> matches =
                SearchAction.findMatchingLines(text.getBytes(charset), "中文");
        assertEquals(1, matches.size());
        assertEquals(1, matches.get(0).lineNumber());
        assertEquals("name=中文", matches.get(0).text());
    }
}
