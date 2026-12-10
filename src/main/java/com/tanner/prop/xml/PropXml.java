package com.tanner.prop.xml;

import com.tanner.dbdriver.entity.DatabaseDriverSetInfo;
import com.tanner.base.XmlUtil;
import com.tanner.prop.entity.DataSourceMeta;
import com.tanner.prop.entity.PropInfo;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.io.File;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

public class PropXml {

    private String xmlPath = "/bin/dbdriverset.xml";

    private String xmlPath2 = "/ierp/bin/dbdriverset.xml";

    public PropInfo loadPropInfo(String propfile) throws Exception {
        return (PropInfo) XMLToObject.getJavaObjectFromFile(propfile, PropInfo.class, true);
    }

    public PropInfo loadPropInfo(File propfile) throws Exception {
        return (PropInfo) XMLToObject.getJavaObjectFromFile(propfile, PropInfo.class, true);
    }

    public DataSourceMeta[] getDSMetaWithDesign(String propfile, String uapHomePath) throws Exception {
        DataSourceMeta[] metas = loadPropInfo(propfile).getDataSource(uapHomePath);
        if (metas == null || metas.length == 0) {
            return new DataSourceMeta[]{new DataSourceMeta()};
        }
        for (int i = 0; i < metas.length; i++) {
            DataSourceMeta meta = metas[i];
            if ("design".equals(meta.getDataSourceName())) {
                if (i != 0) {
                    DataSourceMeta tmp = metas[i];
                    metas[i] = metas[0];
                    metas[0] = tmp;
                }
                return metas;
            }
        }
        DataSourceMeta[] metaswithdesign = new DataSourceMeta[metas.length + 1];
        System.arraycopy(metas, 0, metaswithdesign, 1, metas.length);
        metaswithdesign[0] = (DataSourceMeta) metas[0].clone();
        metaswithdesign[0].setDataSourceName("design");
        metaswithdesign[0].setBase(false);
        return metaswithdesign;
    }

    public void saveMeta(String nchome, DataSourceMeta[] metas, String uapHomePath) throws Exception {
        Path target = Path.of(nchome).toAbsolutePath().normalize();
        Document document = XmlUtil.parse(target.toFile());
        PropInfo original = (PropInfo) XMLToObject.getJavaObjectFromDocument(
                document, PropInfo.class, true);
        Map<String, DataSourceMeta> originalMetas = new LinkedHashMap<>();
        for (DataSourceMeta meta : original.getDataSource(uapHomePath)) {
            originalMetas.put(meta.getDataSourceName(), meta);
        }
        original.setDataSource(metas, uapHomePath);
        original.setEncode(false);
        updateDataSources(document, originalMetas, metas, original.getDataSource(uapHomePath));
        Path parent = target.getParent();
        if (parent == null) {
            throw new IllegalArgumentException("Invalid prop.xml path: " + nchome);
        }
        Files.createDirectories(parent);
        Path temporary = Files.createTempFile(parent, target.getFileName().toString(), ".tmp");
        try {
            String encoding = Objects.requireNonNullElse(document.getXmlEncoding(), "GB2312");
            ObjectToXML.writeDocument(document, temporary, encoding);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void updateDataSources(Document document, Map<String, DataSourceMeta> originalMetas,
                                   DataSourceMeta[] edited, DataSourceMeta[] stored) throws Exception {
        Element root = document.getDocumentElement();
        Map<String, Element> existing = new LinkedHashMap<>();
        for (Node node = root.getFirstChild(); node != null; ) {
            Node next = node.getNextSibling();
            if (node instanceof Element element && "dataSource".equals(element.getTagName())) {
                if ("null".equals(element.getAttribute("arrayValue"))) {
                    root.removeChild(element);
                } else {
                    Element name = child(element, "dataSourceName");
                    String key = name == null ? "design" : "null".equals(name.getAttribute("value"))
                            ? null : name.getTextContent().trim();
                    if (existing.putIfAbsent(key, element) != null) {
                        throw new IllegalArgumentException("重复的数据源名称: " + key);
                    }
                }
            }
            node = next;
        }
        for (int i = 0; i < stored.length; i++) {
            String name = edited[i].getDataSourceName();
            Element current = existing.remove(name);
            Element replacement = ObjectToXML.dataSourceElement(document, stored[i]);
            if (current == null) {
                root.insertBefore(replacement, "design".equals(name) ? child(root, "dataSource") : null);
            } else {
                Element before = ObjectToXML.dataSourceElement(document, originalMetas.get(name));
                Element after = ObjectToXML.dataSourceElement(document, edited[i]);
                for (Node node = replacement.getFirstChild(); node != null; node = node.getNextSibling()) {
                    String field = node.getNodeName();
                    if (!child(before, field).isEqualNode(child(after, field))) {
                        Element oldField = child(current, field);
                        Node newField = node.cloneNode(true);
                        if (oldField == null) {
                            current.appendChild(newField);
                        } else {
                            current.replaceChild(newField, oldField);
                        }
                    }
                }
            }
        }
        existing.values().forEach(root::removeChild);
    }

    private Element child(Element parent, String name) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && name.equals(element.getTagName())) {
                return element;
            }
        }
        return null;
    }

    public DatabaseDriverSetInfo getDriverSet(String nchome) throws Exception {
        String fileName = nchome + this.xmlPath2;
        File file = new File(fileName);
        if (!file.exists()) {
            file = new File(nchome + this.xmlPath);
        }
        if (!file.exists()) {
            throw new IllegalArgumentException("Configuration file not found");
        }
        return (DatabaseDriverSetInfo) XMLToObject.getJavaObjectFromFile(file,
                DatabaseDriverSetInfo.class, true);
    }

}
