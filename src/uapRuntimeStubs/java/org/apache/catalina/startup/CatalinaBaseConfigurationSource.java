package org.apache.catalina.startup;

import org.apache.tomcat.util.file.ConfigurationSource;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.URI;

public class CatalinaBaseConfigurationSource implements ConfigurationSource {
    private final File catalinaBaseFile;

    public CatalinaBaseConfigurationSource(File catalinaBaseFile, String serverXmlPath) {
        this.catalinaBaseFile = catalinaBaseFile;
    }

    @Override
    public Resource getResource(String name) throws IOException {
        File file = new File(catalinaBaseFile, name);
        if (!file.isFile()) {
            throw new IOException("Resource not found: " + name);
        }
        return new Resource(new FileInputStream(file), file.toURI());
    }

    @Override
    public URI getURI(String name) {
        return new File(catalinaBaseFile, name).toURI();
    }
}
