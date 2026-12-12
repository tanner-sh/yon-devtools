package org.apache.tomcat.util.file;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;

public interface ConfigurationSource {

    ConfigurationSource DEFAULT = new ConfigurationSource() {
        @Override
        public Resource getResource(String name) throws IOException {
            throw new IOException("Stub default source: " + name);
        }

        @Override
        public URI getURI(String name) {
            return URI.create(name);
        }
    };

    default Resource getServerXml() throws IOException {
        return getConfResource("server.xml");
    }

    default Resource getSharedWebXml() throws IOException {
        return getConfResource("web.xml");
    }

    default Resource getConfResource(String name) throws IOException {
        return getResource("conf/" + name);
    }

    Resource getResource(String name) throws IOException;

    URI getURI(String name);

    class Resource implements AutoCloseable {
        private final InputStream inputStream;
        private final URI uri;

        public Resource(InputStream inputStream, URI uri) {
            this.inputStream = inputStream;
            this.uri = uri;
        }

        public InputStream getInputStream() {
            return inputStream;
        }

        public URI getURI() {
            return uri;
        }

        @Override
        public void close() throws IOException {
            if (inputStream != null) {
                inputStream.close();
            }
        }
    }
}
