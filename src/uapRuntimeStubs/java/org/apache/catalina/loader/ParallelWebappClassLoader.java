package org.apache.catalina.loader;

import org.apache.catalina.LifecycleException;

public class ParallelWebappClassLoader extends WebappClassLoaderBase {

    public ParallelWebappClassLoader() {
        super();
    }

    public ParallelWebappClassLoader(ClassLoader parent) {
        super(parent);
    }

    @Override
    public ParallelWebappClassLoader copyWithoutTransformers() {
        ParallelWebappClassLoader result = new ParallelWebappClassLoader(getParent());
        super.copyStateWithoutTransformers(result);
        try {
            result.start();
        } catch (LifecycleException e) {
            throw new IllegalStateException(e);
        }
        return result;
    }
}
