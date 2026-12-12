package org.apache.catalina.loader;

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
        return result;
    }
}
