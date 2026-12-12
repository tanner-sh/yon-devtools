package com.tanner.uap.runtime;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Shared system-property contract between the IntelliJ plugin (Java 21)
 * and the lightweight Java 8 UAP debug runtime.
 */
public final class UapRuntimeConstants {

    public static final String PROP_DELEGATE_APPS = "yon.uap.debug.delegateApps";
    public static final String PROP_HOME = "yon.uap.debug.home";
    public static final String PROP_TARGET_MAIN = "yon.uap.debug.targetMainClass";
    public static final String PROP_VERBOSE = "yon.uap.debug.verbose";

    public static final String DEFAULT_TARGET_MAIN = "ufmiddle.start.tomcat.StartDirectServer";

    private UapRuntimeConstants() {
    }

    public static Set<String> parseAppList(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> apps = new LinkedHashSet<String>();
        String[] parts = raw.split(",");
        for (String part : parts) {
            String normalized = normalizeAppName(part);
            if (!normalized.isEmpty()) {
                apps.add(normalized);
            }
        }
        return Collections.unmodifiableSet(apps);
    }

    public static String normalizeAppName(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim().replace('\\', '/');
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    public static boolean isVerbose() {
        return "true".equalsIgnoreCase(System.getProperty(PROP_VERBOSE));
    }
}
