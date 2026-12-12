package com.tanner.uap.runtime;

import org.apache.catalina.LifecycleException;
import org.apache.catalina.loader.ParallelWebappClassLoader;

import java.io.IOException;
import java.net.URL;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Delegating Tomcat WebappClassLoader that deduplicates {@link #getResources(String)}
 * by canonical physical file / JAR entry path while preserving parent-first precedence.
 */
public class DedupParallelWebappClassLoader extends ParallelWebappClassLoader {

    static {
        ClassLoader.registerAsParallelCapable();
    }

    public DedupParallelWebappClassLoader() {
        super();
    }

    public DedupParallelWebappClassLoader(ClassLoader parent) {
        super(parent);
    }

    @Override
    public Enumeration<URL> getResources(String name) throws IOException {
        return deduplicate(super.getResources(name));
    }

    public static Enumeration<URL> deduplicate(Enumeration<URL> rawResources) {
        if (rawResources == null) {
            return Collections.emptyEnumeration();
        }
        Map<String, URL> uniqueByKey = new LinkedHashMap<String, URL>();
        while (rawResources.hasMoreElements()) {
            URL url = rawResources.nextElement();
            if (url == null) {
                continue;
            }
            String key = DedupUrlKey.canonicalKey(url);
            if (!uniqueByKey.containsKey(key)) {
                uniqueByKey.put(key, url);
            }
        }
        return Collections.enumeration(uniqueByKey.values());
    }

    @Override
    public DedupParallelWebappClassLoader copyWithoutTransformers() {
        DedupParallelWebappClassLoader result = new DedupParallelWebappClassLoader(getParent());
        super.copyStateWithoutTransformers(result);
        try {
            result.start();
        } catch (LifecycleException e) {
            throw new IllegalStateException(e);
        }
        return result;
    }
}
