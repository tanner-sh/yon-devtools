package org.apache.catalina;

public interface Lifecycle {
    String BEFORE_START_EVENT = "before_start";
    String CONFIGURE_START_EVENT = "configure_start";
    String AFTER_START_EVENT = "after_start";

    void start() throws LifecycleException;

    void stop() throws LifecycleException;

    void destroy() throws LifecycleException;
}
