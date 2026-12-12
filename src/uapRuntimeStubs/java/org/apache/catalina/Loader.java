package org.apache.catalina;

public interface Loader {
    ClassLoader getClassLoader();

    boolean getDelegate();

    void setDelegate(boolean delegate);
}
