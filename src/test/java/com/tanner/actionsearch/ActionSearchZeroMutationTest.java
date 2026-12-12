package com.tanner.actionsearch;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;

public class ActionSearchZeroMutationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void indexesActionsFromUnmigratedWebInfLibJarsAndRespectsOverridePrecedence() throws Exception {
        Path home = tempFolder.newFolder("unmigrated-fbip").toPath();
        Files.createDirectories(home.resolve("middleware"));
        Path webXml = home.resolve("hotwebs/fbip/WEB-INF/web.xml");
        Files.createDirectories(webXml.getParent());
        Files.write(webXml, "<web-app>nccloud.framework</web-app>".getBytes(StandardCharsets.UTF_8));

        // 1. JAR inside hotwebs/fbip/WEB-INF/lib (NO WEB-INF/extend created!)
        String jarActionXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<actions>\n"
                + "  <action><name>demo.jarOnly</name><label>Jar Only</label><clazz>nccloud.web.JarOnlyAction</clazz></action>\n"
                + "  <action><name>demo.overriddenByExtend</name><label>Old Jar</label><clazz>nccloud.web.OldJarAction</clazz></action>\n"
                + "  <action><name>demo.overriddenByProject</name><label>Old Jar</label><clazz>nccloud.web.OldJarAction2</clazz></action>\n"
                + "</actions>\n";
        writeJarWithXml(
                home.resolve("hotwebs/fbip/WEB-INF/lib/demo_web.jar"),
                "yyconfig/modules/demo/action/demo_action.xml",
                jarActionXml
        );

        // Verify unmigrated Home with NO extend directory still indexes JAR actions cleanly
        List<NccActionItem> jarOnlyItems = MyChooseByNameItemProvider.loadAllNccActionItemsFromHome(
                home.toString(), "fbip", null, null
        );
        assertEquals(3, jarOnlyItems.size());
        assertFalse("Action search must remain strictly read-only and never create WEB-INF/extend",
                Files.exists(home.resolve("hotwebs/fbip/WEB-INF/extend")));

        // 2. Add WEB-INF/extend override
        Path extendXml = home.resolve("hotwebs/fbip/WEB-INF/extend/yyconfig/modules/demo/action/ext_action.xml");
        Files.createDirectories(extendXml.getParent());
        Files.write(extendXml,
                ("<actions>"
                        + "<action><name>demo.overriddenByExtend</name><label>Extend Override</label><clazz>nccloud.web.ExtendAction</clazz></action>"
                        + "<action><name>demo.overriddenByProject</name><label>Extend Override</label><clazz>nccloud.web.ExtendAction2</clazz></action>"
                        + "</actions>").getBytes(StandardCharsets.UTF_8));

        // 3. Add local project yyconfig override
        Path projectRoot = tempFolder.newFolder("local-project").toPath();
        Path projectXml = projectRoot.resolve("src/client/yyconfig/modules/demo/action/local_action.xml");
        Files.createDirectories(projectXml.getParent());
        Files.write(projectXml,
                ("<actions>"
                        + "<action><name>demo.overriddenByProject</name><label>Local Override</label><clazz>nccloud.web.LocalAction</clazz></action>"
                        + "<action><name>demo.localOnly</name><label>Local Only</label><clazz>nccloud.web.LocalOnlyAction</clazz></action>"
                        + "</actions>").getBytes(StandardCharsets.UTF_8));

        List<NccActionItem> merged = MyChooseByNameItemProvider.loadAllNccActionItemsFromHome(
                home.toString(), "fbip", projectRoot.toString(), null
        );
        Map<String, NccActionItem> byName = merged.stream()
                .collect(Collectors.toMap(NccActionItem::getName, Function.identity()));

        assertEquals(4, byName.size());
        assertNotNull(byName.get("demo.jarOnly"));
        assertEquals("nccloud.web.JarOnlyAction", byName.get("demo.jarOnly").getClazz());
        assertEquals("nccloud.web.ExtendAction", byName.get("demo.overriddenByExtend").getClazz());
        assertEquals("nccloud.web.LocalAction", byName.get("demo.overriddenByProject").getClazz());
        assertEquals("nccloud.web.LocalOnlyAction", byName.get("demo.localOnly").getClazz());
    }

    @Test
    public void invalidatesActionCacheWhenOlderXmlFileChangesWithSameLengthAndLowerMtimeThanSibling() throws Exception {
        Path home = tempFolder.newFolder("cache-home").toPath();
        Path src = tempFolder.newFolder("cache-src").toPath();
        String xml = "<actions><action><name>a</name><clazz>demo.A</clazz></action></actions>";
        Path a = src.resolve("src/client/yyconfig/modules/m/action/a.xml");
        Path b = src.resolve("src/client/yyconfig/modules/m/action/b.xml");
        Files.createDirectories(a.getParent());
        Files.writeString(a, xml, StandardCharsets.UTF_8);
        Files.writeString(b, "<actions/>", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(a, java.nio.file.attribute.FileTime.fromMillis(100_000));
        Files.setLastModifiedTime(b, java.nio.file.attribute.FileTime.fromMillis(300_000));

        assertEquals(
                "demo.A",
                MyChooseByNameItemProvider.loadAllNccActionItemsFromHome(home.toString(), "nccloud", src.toString(), null)
                        .get(0).getClazz()
        );

        // Update a.xml with same length ("demo.A" -> "demo.B") and mtime 200_000 (< b.xml's 300_000)
        Files.writeString(a, xml.replace("demo.A", "demo.B"), StandardCharsets.UTF_8);
        Files.setLastModifiedTime(a, java.nio.file.attribute.FileTime.fromMillis(200_000));

        assertEquals(
                "Per-file modification stamp must invalidate cache even when max mtime and total bytes stay unchanged",
                "demo.B",
                MyChooseByNameItemProvider.loadAllNccActionItemsFromHome(home.toString(), "nccloud", src.toString(), null)
                        .get(0).getClazz()
        );
    }

    @Test
    public void hotSearchReusesResultsAndVfsRefreshesOnlyChangedSource() throws Exception {
        var cache = new ActionFileCache();
        String home = tempFolder.newFolder().getAbsolutePath();
        Path src = tempFolder.newFolder().toPath();
        Path dir = Files.createDirectories(src.resolve("yyconfig/modules/m/action"));
        Path a = Files.writeString(dir.resolve("a.xml"), "<actions><action name='a' label='Old'/></actions>");
        Files.writeString(dir.resolve("b.xml"), "<actions><action name='b'/></actions>");
        var first = cache.load(home, null, src.toString(), null);
        org.junit.Assert.assertSame(first, cache.load(home, null, src.toString(), null));
        var stamp = Files.getLastModifiedTime(a);
        Files.writeString(a, "<actions><action name='a' label='New'/></actions>");
        Files.setLastModifiedTime(a, stamp);
        cache.invalidate(kotlin.sequences.SequencesKt.sequenceOf(a.toString().replace('\\', '/')));
        var next = cache.load(home, null, src.toString(), null);
        assertEquals("New", next.get(0).getLabel());
        org.junit.Assert.assertSame(first.get(1), next.get(1));
        assertEquals(true, MyChooseByNameItemProvider.matches(next.get(0), "new"));
        assertEquals(0, cache.load(home, null, null, null).size());
    }

    private static void writeJarWithXml(Path jarPath, String entryName, String xmlContent) throws IOException {
        Files.createDirectories(jarPath.getParent());
        try (OutputStream fos = Files.newOutputStream(jarPath);
             JarOutputStream jos = new JarOutputStream(fos)) {
            jos.putNextEntry(new JarEntry("yyconfig/"));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry(entryName));
            jos.write(xmlContent.getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
    }
}
