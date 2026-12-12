package org.apache.catalina;

public interface Context extends Lifecycle {
    String getPath();

    String getDocBase();

    Loader getLoader();

    void setLoader(Loader loader);

    ClassLoader getParentClassLoader();
}
