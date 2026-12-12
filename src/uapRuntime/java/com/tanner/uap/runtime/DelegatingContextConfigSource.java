package com.tanner.uap.runtime;

import org.apache.tomcat.util.file.ConfigurationSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Wrapping {@link ConfigurationSource} that injects {@link UapDebugContextLifecycleListener}
 * into {@code conf/context.xml} in memory without modifying any file inside NC Home.
 * Existing {@code conf/context.xml} content (if any) is preserved and merged losslessly.
 */
public class DelegatingContextConfigSource implements ConfigurationSource {

    static final String LISTENER_CLASS = UapDebugContextLifecycleListener.class.getName();
    private static final String LISTENER_ELEMENT =
            "    <Listener className=\"" + LISTENER_CLASS + "\"/>\n";
    private static final String SYNTHETIC_CONTEXT_XML =
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<Context>\n"
                    + LISTENER_ELEMENT
                    + "</Context>\n";

    private final ConfigurationSource delegate;

    public DelegatingContextConfigSource(ConfigurationSource delegate) {
        this.delegate = delegate != null ? delegate : ConfigurationSource.DEFAULT;
    }

    @Override
    public Resource getResource(String name) throws IOException {
        if (!isDefaultContextXml(name)) {
            return delegate.getResource(name);
        }
        Resource existing = null;
        try {
            existing = delegate.getResource(name);
        } catch (IOException ignored) {
            // Home has no conf/context.xml; synthesize minimal one below.
        }
        if (existing == null || existing.getInputStream() == null) {
            return new Resource(
                    new ByteArrayInputStream(SYNTHETIC_CONTEXT_XML.getBytes(StandardCharsets.UTF_8)),
                    resolveValidFileUri(name)
            );
        }
        try {
            String originalXml = readUtf8(existing.getInputStream());
            String mergedXml = injectListenerIntoContextXml(originalXml);
            URI uri = existing.getURI() != null ? existing.getURI() : resolveValidFileUri(name);
            return new Resource(
                    new ByteArrayInputStream(mergedXml.getBytes(StandardCharsets.UTF_8)),
                    uri
            );
        } finally {
            try {
                existing.close();
            } catch (IOException ignored) {
            }
        }
    }

    private URI resolveValidFileUri(String name) {
        try {
            URI candidate = delegate.getURI(name);
            if (candidate != null && isValidUrlUri(candidate)) {
                return candidate;
            }
        } catch (Exception ignored) {
        }
        return new java.io.File(System.getProperty("user.dir", "."), "conf/context.xml").toURI();
    }

    private static boolean isValidUrlUri(URI uri) {
        try {
            uri.toURL();
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    @Override
    public URI getURI(String name) {
        return delegate.getURI(name);
    }

    static boolean isDefaultContextXml(String name) {
        if (name == null) {
            return false;
        }
        String normalized = name.trim().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        return "conf/context.xml".equals(normalized);
    }

    public static String injectListenerIntoContextXml(String originalXml) {
        if (originalXml == null || originalXml.trim().isEmpty()) {
            return SYNTHETIC_CONTEXT_XML;
        }
        if (originalXml.contains(LISTENER_CLASS)) {
            return originalXml;
        }
        String lower = originalXml.toLowerCase(Locale.ROOT);
        int closeIdx = lower.lastIndexOf("</context>");
        if (closeIdx >= 0) {
            return originalXml.substring(0, closeIdx)
                    + "\n" + LISTENER_ELEMENT
                    + originalXml.substring(closeIdx);
        }
        int openIdx = lower.indexOf("<context");
        if (openIdx >= 0) {
            int selfCloseIdx = originalXml.indexOf("/>", openIdx);
            int openEndIdx = originalXml.indexOf('>', openIdx);
            if (selfCloseIdx >= 0 && selfCloseIdx + 1 == openEndIdx) {
                return originalXml.substring(0, selfCloseIdx)
                        + ">\n" + LISTENER_ELEMENT + "</Context>"
                        + originalXml.substring(openEndIdx + 1);
            }
        }
        return SYNTHETIC_CONTEXT_XML;
    }

    private static String readUtf8(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
