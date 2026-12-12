package org.apache.catalina;

public interface Loader {
    boolean getDelegate();

    void setDelegate(boolean delegate);
}
