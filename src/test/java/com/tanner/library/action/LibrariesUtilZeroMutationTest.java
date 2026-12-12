package com.tanner.library.action;

import com.tanner.base.ClassPathConstantUtil;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class LibrariesUtilZeroMutationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void zeroMutationModeNeverTouchesHomeAndScopesActiveWebApp() throws Exception {
        Path home = tempFolder.newFolder("multi-app-home").toPath();
        writeJar(home.resolve("middleware/tcsrc.jar"),
                "org/apache/tomcat/util/file/ConfigFileLoader.class",
                "org/apache/catalina/loader/ParallelWebappClassLoader.class");
        Files.createDirectories(home.resolve("ant/lib"));
        Files.createDirectories(home.resolve("framework"));
        Files.createDirectories(home.resolve("langlib"));
        Files.createDirectories(home.resolve("lib"));
        Files.createDirectories(home.resolve("ejb"));
        Files.createDirectories(home.resolve("resources"));
        Files.createDirectories(home.resolve("external/classes/nccloud/framework/core/config"));
        Files.write(
                home.resolve("external/classes/nccloud/framework/core/config/ResourceInitor.class"),
                new byte[]{9, 8, 7}
        );
        writeJar(home.resolve("external/lib/old-shared.jar"), "nccloud/Old.class");

        // nccloud1 (unmigrated target app)
        Files.createDirectories(home.resolve("hotwebs/nccloud1/WEB-INF/classes/nccloud/custom"));
        Files.write(
                home.resolve("hotwebs/nccloud1/WEB-INF/classes/nccloud/custom/Patch.class"),
                new byte[]{1, 2, 3}
        );
        writeText(home.resolve("hotwebs/nccloud1/WEB-INF/web.xml"), "<web-app>nccloud.framework</web-app>");
        writeJar(home.resolve("hotwebs/nccloud1/WEB-INF/lib/biz1.jar"),
                "nccloud/Biz1.class",
                "yyconfig/modules/demo/action/demo.xml");

        // nccloud2 (sibling app that MUST NOT leak onto classpath when nccloud1 is selected)
        writeText(home.resolve("hotwebs/nccloud2/WEB-INF/web.xml"), "<web-app>nccloud.framework</web-app>");
        writeJar(home.resolve("hotwebs/nccloud2/WEB-INF/lib/biz2.jar"), "nccloud/Biz2.class");

        Map<String, String> beforeSnapshot = snapshotTree(home);

        Map<String, List<String>> paths = LibrariesUtil.computeZeroMutationLibraryPaths(home, "nccloud1");

        Map<String, String> afterSnapshot = snapshotTree(home);
        assertEquals("Zero-mutation mode must leave every single file and hash in Home untouched",
                beforeSnapshot, afterSnapshot);
        assertFalse("Zero-mutation mode must never create WEB-INF/extend",
                Files.exists(home.resolve("hotwebs/nccloud1/WEB-INF/extend")));

        // Verify NCCloud_Library precedes Product_Common_Library in library order
        List<String> order = ClassPathConstantUtil.getNCLibrary();
        assertTrue(order.indexOf(ClassPathConstantUtil.PATH_NAME_NCCLOUD)
                < order.indexOf(ClassPathConstantUtil.PATH_NAME_PRODUCT));

        // Verify NCCloud_Library has exact precedence: WEB-INF/classes -> external/classes -> WEB-INF/lib
        List<String> nccloudRoots = paths.get(ClassPathConstantUtil.PATH_NAME_NCCLOUD);
        assertNotNull(nccloudRoots);
        assertEquals(3, nccloudRoots.size());
        assertEquals(home.resolve("hotwebs/nccloud1/WEB-INF/classes").toAbsolutePath().normalize().toString(), nccloudRoots.get(0));
        assertEquals(home.resolve("external/classes").toAbsolutePath().normalize().toString(), nccloudRoots.get(1));
        assertEquals(home.resolve("hotwebs/nccloud1/WEB-INF/lib").toAbsolutePath().normalize().toString(), nccloudRoots.get(2));

        // Sibling app nccloud2 must NOT appear anywhere in computed library paths
        for (List<String> rootList : paths.values()) {
            for (String root : rootList) {
                assertFalse("Sibling app nccloud2 must not leak into classpath: " + root,
                        root.contains("nccloud2"));
            }
        }
    }

    @Test
    public void zeroMutationModeSupportsFbip82SpringBootLayout() throws Exception {
        Path outer = tempFolder.newFolder("fbip_v82_home").toPath();
        Path fbip = outer.resolve("fbip");
        writeText(fbip.resolve("WEB-INF/classes/nccloud/FBIPApplication.class"), "boot");
        writeJar(fbip.resolve("WEB-INF/lib/platform.jar"), "nccloud/Platform.class");
        Files.createDirectories(fbip.resolve("langlib"));
        Files.createDirectories(fbip.resolve("resources"));

        Map<String, String> before = snapshotTree(outer);
        Map<String, List<String>> paths = LibrariesUtil.computeZeroMutationLibraryPaths(outer, null);
        assertEquals(before, snapshotTree(outer));

        List<String> nccloudRoots = paths.get(ClassPathConstantUtil.PATH_NAME_NCCLOUD);
        assertNotNull(nccloudRoots);
        assertEquals(2, nccloudRoots.size());
        assertEquals(fbip.resolve("WEB-INF/classes").toAbsolutePath().normalize().toString(), nccloudRoots.get(0));
        assertEquals(fbip.resolve("WEB-INF/lib").toAbsolutePath().normalize().toString(), nccloudRoots.get(1));
        assertTrue(paths.get(ClassPathConstantUtil.PATH_NAME_MIDDLEWARE).isEmpty());
        assertEquals(1, paths.get(ClassPathConstantUtil.PATH_NAME_RESOURCES).size());
    }

    private static Map<String, String> snapshotTree(Path root) throws Exception {
        Map<String, String> result = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(root)) {
            walk.forEach(p -> {
                String rel = root.relativize(p).toString().replace('\\', '/');
                if (rel.isEmpty()) return;
                try {
                    if (Files.isDirectory(p)) {
                        result.put(rel, "DIR");
                    } else {
                        MessageDigest md = MessageDigest.getInstance("SHA-256");
                        byte[] digest = md.digest(Files.readAllBytes(p));
                        StringBuilder hex = new StringBuilder();
                        for (byte b : digest) {
                            hex.append(String.format("%02x", b));
                        }
                        result.put(rel, hex.toString());
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        }
        return result;
    }

    private static void writeText(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        Files.write(path, content.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeJar(Path jarPath, String... entryNames) throws IOException {
        Files.createDirectories(jarPath.getParent());
        try (OutputStream fos = Files.newOutputStream(jarPath);
             JarOutputStream jos = new JarOutputStream(fos)) {
            for (String entryName : entryNames) {
                jos.putNextEntry(new JarEntry(entryName));
                jos.write(new byte[]{1, 2, 3});
                jos.closeEntry();
            }
        }
    }
}
