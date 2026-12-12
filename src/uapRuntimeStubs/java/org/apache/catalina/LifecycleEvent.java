package org.apache.catalina;

import java.util.EventObject;

public final class LifecycleEvent extends EventObject {
    private static final long serialVersionUID = 1L;
    private final String type;
    private final Object data;

    public LifecycleEvent(Lifecycle lifecycle, String type, Object data) {
        super(lifecycle);
        this.type = type;
        this.data = data;
    }

    public Lifecycle getLifecycle() {
        return (Lifecycle) getSource();
    }

    public String getType() {
        return type;
    }

    public Object getData() {
        return data;
    }
}
