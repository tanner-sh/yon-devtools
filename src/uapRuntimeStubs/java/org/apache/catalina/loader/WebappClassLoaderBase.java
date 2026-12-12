package org.apache.catalina.loader;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Enumeration;

public abstract class WebappClassLoaderBase extends URLClassLoader {

    protected WebappClassLoaderBase() {
        super(new URL[0]);
    }

    protected WebappClassLoaderBase(ClassLoader parent) {
        super(new URL[0], parent);
    }

    protected void copyStateWithoutTransformers(WebappClassLoaderBase base) {
        // Stub for compile-only compatibility with Tomcat 8.5 / 9.
    }

    public abstract ClassLoader copyWithoutTransformers();

    @Override
    public Enumeration<URL> getResources(String name) throws IOException {
        return super.getResources(name);
    }
}
