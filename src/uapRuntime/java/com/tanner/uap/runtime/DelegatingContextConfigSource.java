package com.tanner.uap.runtime;

import org.apache.tomcat.util.file.ConfigurationSource;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.io.StringWriter;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
            byte[] originalBytes = readAllBytes(existing.getInputStream());
            byte[] mergedBytes = injectListenerIntoContextXmlBytes(originalBytes);
            URI uri = existing.getURI() != null ? existing.getURI() : resolveValidFileUri(name);
            return new Resource(
                    new ByteArrayInputStream(mergedBytes),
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

    private static final Pattern CLOSE_CONTEXT_TAG_PATTERN =
            Pattern.compile("</\\s*Context\\s*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern SELF_CLOSING_CONTEXT_PATTERN =
            Pattern.compile("(<\\s*Context\\b[^>]*?)/>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern XML_ENCODING_PATTERN =
            Pattern.compile("<\\?xml[^>]*encoding\\s*=\\s*[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE);

    public static byte[] injectListenerIntoContextXmlBytes(byte[] originalBytes) {
        if (originalBytes == null || originalBytes.length == 0) {
            return SYNTHETIC_CONTEXT_XML.getBytes(StandardCharsets.UTF_8);
        }
        String asciiHead = new String(originalBytes, 0, Math.min(originalBytes.length, 256), StandardCharsets.ISO_8859_1);
        String declaredEncoding = extractDeclaredEncoding(asciiHead);
        Charset charset = resolveCharsetOrUtf8(declaredEncoding);
        String trimmedProbe = new String(originalBytes, charset).trim();
        if (trimmedProbe.isEmpty()) {
            return SYNTHETIC_CONTEXT_XML.getBytes(StandardCharsets.UTF_8);
        }
        try {
            Document doc = newSecureDocumentBuilder().parse(new ByteArrayInputStream(originalBytes));
            String effectiveEncoding = doc.getXmlEncoding() != null ? doc.getXmlEncoding() : charset.name();
            if (isContextRoot(doc.getDocumentElement())) {
                if (hasRegisteredListener(doc.getDocumentElement())) {
                    return originalBytes;
                }
                appendListenerElement(doc, doc.getDocumentElement());
                boolean includeDecl = asciiHead.trim().startsWith("<?xml");
                return serializeDocumentToBytes(doc, effectiveEncoding, includeDecl);
            }
        } catch (Exception ignored) {
            // Fall back to whitespace-tolerant text merge below without discarding user configuration.
        }
        String merged = fallbackTextInject(new String(originalBytes, charset));
        return merged.getBytes(charset);
    }

    public static String injectListenerIntoContextXml(String originalXml) {
        if (originalXml == null || originalXml.trim().isEmpty()) {
            return SYNTHETIC_CONTEXT_XML;
        }
        try {
            Document doc = newSecureDocumentBuilder().parse(new InputSource(new StringReader(originalXml)));
            if (isContextRoot(doc.getDocumentElement())) {
                if (hasRegisteredListener(doc.getDocumentElement())) {
                    return originalXml;
                }
                appendListenerElement(doc, doc.getDocumentElement());
                String encoding = extractDeclaredEncoding(originalXml);
                if (encoding == null) {
                    encoding = doc.getXmlEncoding() != null ? doc.getXmlEncoding() : "UTF-8";
                }
                boolean includeDecl = originalXml.trim().startsWith("<?xml");
                return serializeDocumentToString(doc, encoding, includeDecl);
            }
        } catch (Exception ignored) {
            // Fall back to whitespace-tolerant text merge below.
        }
        return fallbackTextInject(originalXml);
    }

    private static DocumentBuilder newSecureDocumentBuilder() throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setIgnoringComments(false);
        factory.setExpandEntityReferences(false);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        return factory.newDocumentBuilder();
    }

    private static boolean isContextRoot(Element root) {
        if (root == null) {
            return false;
        }
        String name = root.getLocalName() != null ? root.getLocalName() : root.getTagName();
        return "context".equalsIgnoreCase(name);
    }

    private static boolean hasRegisteredListener(Element root) {
        NodeList children = root.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child.getNodeType() == Node.ELEMENT_NODE) {
                Element elem = (Element) child;
                String name = elem.getLocalName() != null ? elem.getLocalName() : elem.getTagName();
                if ("listener".equalsIgnoreCase(name)
                        && LISTENER_CLASS.equals(elem.getAttribute("className").trim())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void appendListenerElement(Document doc, Element root) {
        String ns = root.getNamespaceURI();
        Element listener = (ns == null || ns.isEmpty())
                ? doc.createElement("Listener")
                : doc.createElementNS(ns, "Listener");
        listener.setAttribute("className", LISTENER_CLASS);
        root.appendChild(doc.createTextNode("\n    "));
        root.appendChild(listener);
        root.appendChild(doc.createTextNode("\n"));
    }

    private static String serializeDocumentToString(Document doc, String encoding, boolean includeXmlDecl)
            throws Exception {
        Transformer transformer = newTransformer(encoding, includeXmlDecl);
        StringWriter writer = new StringWriter();
        transformer.transform(new DOMSource(doc), new StreamResult(writer));
        return writer.toString();
    }

    private static byte[] serializeDocumentToBytes(Document doc, String encoding, boolean includeXmlDecl)
            throws Exception {
        Transformer transformer = newTransformer(encoding, includeXmlDecl);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        transformer.transform(new DOMSource(doc), new StreamResult(out));
        return out.toByteArray();
    }

    private static Transformer newTransformer(String encoding, boolean includeXmlDecl) throws Exception {
        TransformerFactory tf = TransformerFactory.newInstance();
        try {
            tf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        } catch (Exception ignored) {
        }
        Transformer transformer = tf.newTransformer();
        transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, includeXmlDecl ? "no" : "yes");
        transformer.setOutputProperty(OutputKeys.ENCODING, encoding != null ? encoding : "UTF-8");
        return transformer;
    }

    private static String fallbackTextInject(String originalXml) {
        if (originalXml.contains(LISTENER_CLASS)) {
            return originalXml;
        }
        Matcher closeMatcher = CLOSE_CONTEXT_TAG_PATTERN.matcher(originalXml);
        int lastStart = -1;
        while (closeMatcher.find()) {
            lastStart = closeMatcher.start();
        }
        if (lastStart >= 0) {
            return originalXml.substring(0, lastStart)
                    + "\n" + LISTENER_ELEMENT
                    + originalXml.substring(lastStart);
        }
        Matcher selfCloseMatcher = SELF_CLOSING_CONTEXT_PATTERN.matcher(originalXml);
        if (selfCloseMatcher.find()) {
            return originalXml.substring(0, selfCloseMatcher.start())
                    + selfCloseMatcher.group(1)
                    + ">\n" + LISTENER_ELEMENT + "</Context>"
                    + originalXml.substring(selfCloseMatcher.end());
        }
        return originalXml;
    }

    private static String extractDeclaredEncoding(String xmlHead) {
        if (xmlHead == null) {
            return null;
        }
        Matcher m = XML_ENCODING_PATTERN.matcher(xmlHead);
        return m.find() ? m.group(1).trim() : null;
    }

    private static Charset resolveCharsetOrUtf8(String name) {
        if (name == null || name.isEmpty()) {
            return StandardCharsets.UTF_8;
        }
        try {
            return Charset.forName(name);
        } catch (Exception ignored) {
            return StandardCharsets.UTF_8;
        }
    }

    private static byte[] readAllBytes(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }
}
