package com.tanner.uap.runtime;

import com.tanner.debug.util.UapDebugRuntimeLocator;
import org.apache.catalina.Context;
import org.apache.catalina.Lifecycle;
import org.apache.catalina.LifecycleEvent;
import org.apache.catalina.LifecycleException;
import org.apache.catalina.Loader;
import org.apache.catalina.loader.WebappLoader;
import org.apache.tomcat.util.file.ConfigFileLoader;
import org.apache.tomcat.util.file.ConfigurationSource;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class UapDebugRuntimeTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void dedupUrlKeyAndClassLoaderCollapseDuplicatePhysicalSourcesPreservingOrder() throws Exception {
        Path dir = tempFolder.newFolder("resources").toPath();
        Path projectXml = dir.resolve("project/spring.xml");
        Path jarFile = dir.resolve("lib/module.jar");
        Files.createDirectories(projectXml.getParent());
        Files.createDirectories(jarFile.getParent());
        Files.write(projectXml, "<beans/>".getBytes(StandardCharsets.UTF_8));
        Files.write(jarFile, new byte[]{1, 2, 3});

        URL projectUrl = projectXml.toUri().toURL();
        URL jarUrl1 = URI.create("jar:" + jarFile.toUri() + "!/META-INF/spring.xml").toURL();
        // Same physical JAR expressed with a redundant "/./" segment
        URL jarUrl2 = URI.create("jar:" + dir.toUri() + "lib/./module.jar!/META-INF/spring.xml").toURL();

        assertEquals(DedupUrlKey.canonicalKey(jarUrl1), DedupUrlKey.canonicalKey(jarUrl2));
        assertFalse(DedupUrlKey.canonicalKey(projectUrl).equals(DedupUrlKey.canonicalKey(jarUrl1)));

        Enumeration<URL> raw = Collections.enumeration(Arrays.asList(projectUrl, jarUrl1, jarUrl2));
        Enumeration<URL> deduped = DedupParallelWebappClassLoader.deduplicate(raw);
        List<URL> list = Collections.list(deduped);
        assertEquals(2, list.size());
        assertEquals(projectUrl, list.get(0));
        assertEquals(jarUrl1, list.get(1));
    }

    @Test
    public void delegatingContextConfigSourceSynthesizesAndMergesLosslessly() throws Exception {
        ConfigurationSource emptyDelegate = new ConfigurationSource() {
            @Override
            public Resource getResource(String name) throws IOException {
                throw new IOException("not found: " + name);
            }

            @Override
            public URI getURI(String name) {
                return URI.create("file:///tmp/" + name);
            }
        };

        DelegatingContextConfigSource source = new DelegatingContextConfigSource(emptyDelegate);
        try (ConfigurationSource.Resource res = source.getResource("conf/context.xml")) {
            assertNotNull("Synthetic Resource URI must convert to a valid URL for Tomcat ContextConfig",
                    res.getURI().toURL());
            String xml = new String(res.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(xml.contains("<Context>"));
            assertTrue(xml.contains(UapDebugContextLifecycleListener.class.getName()));
        }

        // Existing conf/context.xml should preserve its attributes & child nodes while appending Listener
        final String original = "<Context antiResourceLocking=\"false\">\n    <WatchedResource>WEB-INF/web.xml</WatchedResource>\n</Context>\n";
        ConfigurationSource existingDelegate = new ConfigurationSource() {
            @Override
            public Resource getResource(String name) {
                return new Resource(
                        new ByteArrayInputStream(original.getBytes(StandardCharsets.UTF_8)),
                        URI.create("file:///home/conf/context.xml")
                );
            }

            @Override
            public URI getURI(String name) {
                return URI.create("file:///home/" + name);
            }
        };

        DelegatingContextConfigSource mergingSource = new DelegatingContextConfigSource(existingDelegate);
        try (ConfigurationSource.Resource res = mergingSource.getResource("conf/context.xml")) {
            String merged = new String(res.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(merged.contains("antiResourceLocking=\"false\""));
            assertTrue(merged.contains("<WatchedResource>WEB-INF/web.xml</WatchedResource>"));
            assertTrue(merged.contains(UapDebugContextLifecycleListener.class.getName()));
            // Idempotent if called again on already-merged XML
            assertEquals(merged, DelegatingContextConfigSource.injectListenerIntoContextXml(merged));
        }

        // Self-closing <Context/> is expanded cleanly
        String selfClosingMerged = DelegatingContextConfigSource.injectListenerIntoContextXml("<Context reloadable=\"false\"/>");
        assertTrue(selfClosingMerged.contains("reloadable=\"false\">"));
        assertTrue(selfClosingMerged.contains(UapDebugContextLifecycleListener.class.getName()));
        assertTrue(selfClosingMerged.contains("</Context>"));
    }

    @Test
    public void lifecycleListenerOnlyConfiguresTargetDelegateApps() {
        UapDebugContextLifecycleListener listener =
                new UapDebugContextLifecycleListener(new HashSet<>(Collections.singletonList("nccloud")));

        FakeContext nccloudCtx = new FakeContext("/nccloud", "/home/hotwebs/nccloud");
        FakeContext fsCtx = new FakeContext("/fs", "/home/hotwebs/fs");

        listener.lifecycleEvent(new LifecycleEvent(nccloudCtx, Lifecycle.BEFORE_START_EVENT, null));
        listener.lifecycleEvent(new LifecycleEvent(fsCtx, Lifecycle.BEFORE_START_EVENT, null));

        assertTrue(nccloudCtx.delegate);
        assertNotNull(nccloudCtx.loader);
        assertTrue(nccloudCtx.loader instanceof WebappLoader);
        WebappLoader wl = (WebappLoader) nccloudCtx.loader;
        assertTrue(wl.getDelegate());
        assertEquals(DedupParallelWebappClassLoader.class.getName(), wl.getLoaderClass());

        // Non-target /fs context stays strictly untouched (default child-first)
        assertFalse(fsCtx.delegate);
        assertNull(fsCtx.loader);

        // R3: AFTER_START_EVENT verifies loader.delegate==true and DedupParallelWebappClassLoader
        wl.setClassLoader(new DedupParallelWebappClassLoader(getClass().getClassLoader()));
        listener.lifecycleEvent(new LifecycleEvent(nccloudCtx, Lifecycle.AFTER_START_EVENT, null));

        // If something silently reverted classloader or delegate, AFTER_START_EVENT fails fast
        wl.setClassLoader(getClass().getClassLoader());
        try {
            listener.lifecycleEvent(new LifecycleEvent(nccloudCtx, Lifecycle.AFTER_START_EVENT, null));
            fail("Expected IllegalStateException when active classloader is not DedupParallelWebappClassLoader");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("DedupParallelWebappClassLoader"));
        }
    }

    @Test
    public void bootstrapFailsFastWhenConfigFileLoaderWasPreInitialized() throws Exception {
        Field sourceField = ConfigFileLoader.class.getDeclaredField("source");
        sourceField.setAccessible(true);
        Object previous = sourceField.get(null);
        try {
            sourceField.set(null, ConfigurationSource.DEFAULT);
            try {
                Tomcat85HookInstaller.installOrFail(new File("."));
                fail("Expected IllegalStateException when ConfigFileLoader is already initialized");
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage().contains("ConfigFileLoader was already initialized"));
            }
        } finally {
            sourceField.set(null, previous);
        }
    }

    @Test
    public void copyWithoutTransformersReturnsStartedDedupLoaderThatCanReadAndStop() throws Exception {
        DedupParallelWebappClassLoader original = new DedupParallelWebappClassLoader(getClass().getClassLoader());
        original.start();
        DedupParallelWebappClassLoader copy = original.copyWithoutTransformers();
        try {
            assertTrue("Cloned loader must already be started (R4)", copy.isStubStarted());
            // Must not throw IllegalStateException on getResources
            Enumeration<URL> resources = copy.getResources("META-INF/MANIFEST.MF");
            assertNotNull(resources);
        } finally {
            copy.stop();
            copy.destroy();
            original.stop();
            original.destroy();
        }
        assertFalse(copy.isStubStarted());
    }

    @Test
    public void bundledRuntimeJarExtractsCleanlyWithJava8BytecodeAndNoStubs() throws Exception {
        Path cacheDir = tempFolder.newFolder("runtime-cache").toPath();
        Path extracted = UapDebugRuntimeLocator.extractRuntimeJarTo(cacheDir);
        assertTrue(Files.isRegularFile(extracted));

        List<String> entries = new ArrayList<>();
        try (JarFile jar = new JarFile(extracted.toFile())) {
            Enumeration<JarEntry> en = jar.entries();
            while (en.hasMoreElements()) {
                entries.add(en.nextElement().getName());
            }
            assertTrue(entries.contains("com/tanner/uap/runtime/UapDebugBootstrapMain.class"));
            assertTrue(entries.contains("com/tanner/uap/runtime/DedupParallelWebappClassLoader.class"));
            assertFalse("Stub classes must never be packaged", entries.stream().anyMatch(e -> e.startsWith("org/apache/")));
            assertFalse("plugin.xml must not be inside runtime JAR", entries.contains("META-INF/plugin.xml"));

            // Verify Java 8 major classfile version (52)
            JarEntry mainEntry = jar.getJarEntry("com/tanner/uap/runtime/UapDebugBootstrapMain.class");
            assertNotNull(mainEntry);
            try (InputStream is = jar.getInputStream(mainEntry);
                 DataInputStream dis = new DataInputStream(is)) {
                int magic = dis.readInt();
                assertEquals(0xCAFEBABE, magic);
                dis.readUnsignedShort(); // minor
                int major = dis.readUnsignedShort();
                assertEquals("Runtime classes must target Java 8 (major 52)", 52, major);
            }
        }
    }

    @Test
    public void contextXmlInjectionPreservesClosingTagWhitespaceAttributesCommentsAndEncoding() throws Exception {
        String xml = "<!-- keep comment --><Context reloadable=\"true\"><WatchedResource>WEB-INF/web.xml</WatchedResource></Context >";
        String merged = DelegatingContextConfigSource.injectListenerIntoContextXml(xml);
        assertTrue("Must preserve WatchedResource: " + merged, merged.contains("WatchedResource"));
        assertTrue("Must preserve reloadable attribute: " + merged, merged.contains("reloadable=\"true\""));
        assertTrue("Must preserve XML comment: " + merged, merged.contains("keep comment"));
        assertTrue("Must inject listener: " + merged, merged.contains(UapDebugContextLifecycleListener.class.getName()));

        // Preserve non-UTF-8 encoding (e.g. GBK) via byte-level API
        String gbkXml = "<?xml version=\"1.0\" encoding=\"GBK\"?>\n<!-- 中文注释 --><Context reloadable=\"true\"><WatchedResource>WEB-INF/web.xml</WatchedResource></Context >";
        byte[] gbkBytes = gbkXml.getBytes(java.nio.charset.Charset.forName("GBK"));
        byte[] mergedGbkBytes = DelegatingContextConfigSource.injectListenerIntoContextXmlBytes(gbkBytes);
        String decodedGbk = new String(mergedGbkBytes, java.nio.charset.Charset.forName("GBK"));
        assertTrue("Must preserve GBK comment: " + decodedGbk, decodedGbk.contains("中文注释"));
        assertTrue("Must preserve WatchedResource: " + decodedGbk, decodedGbk.contains("WatchedResource"));
        assertTrue("Must inject listener: " + decodedGbk, decodedGbk.contains(UapDebugContextLifecycleListener.class.getName()));
    }

    private static final class FakeContext implements Context {
        private final String path;
        private final String docBase;
        private Loader loader;
        private boolean delegate;

        FakeContext(String path, String docBase) {
            this.path = path;
            this.docBase = docBase;
        }

        public void setDelegate(boolean delegate) {
            this.delegate = delegate;
        }

        @Override
        public String getPath() {
            return path;
        }

        @Override
        public String getDocBase() {
            return docBase;
        }

        @Override
        public Loader getLoader() {
            return loader;
        }

        @Override
        public void setLoader(Loader loader) {
            this.loader = loader;
        }

        @Override
        public ClassLoader getParentClassLoader() {
            return FakeContext.class.getClassLoader();
        }

        @Override
        public void start() throws LifecycleException {
        }

        @Override
        public void stop() throws LifecycleException {
        }

        @Override
        public void destroy() throws LifecycleException {
        }
    }
}
