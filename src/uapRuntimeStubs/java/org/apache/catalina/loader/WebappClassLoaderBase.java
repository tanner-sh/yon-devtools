package org.apache.catalina.loader;

import org.apache.catalina.Lifecycle;
import org.apache.catalina.LifecycleException;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Enumeration;

public abstract class WebappClassLoaderBase extends URLClassLoader implements Lifecycle {

    private boolean started;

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
    public void start() throws LifecycleException {
        this.started = true;
    }

    @Override
    public void stop() throws LifecycleException {
        this.started = false;
    }

    @Override
    public void destroy() throws LifecycleException {
        this.started = false;
    }

    public boolean isStubStarted() {
        return started;
    }

    @Override
    public Enumeration<URL> getResources(String name) throws IOException {
        if (!started) {
            throw new IllegalStateException("ClassLoader not started");
        }
        return super.getResources(name);
    }
}
