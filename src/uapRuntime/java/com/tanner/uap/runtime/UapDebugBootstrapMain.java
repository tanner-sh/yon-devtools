package com.tanner.uap.runtime;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Set;

/**
 * Lightweight zero-dependency Java 8 launcher invoked transparently by IntelliJ IDEA
 * when starting a UAP Server in zero-mutation mode.
 *
 * <p>Installs the in-memory Tomcat {@code ConfigFileLoader} hook (for Tomcat 8.5 / 9)
 * before delegating directly to {@code ufmiddle.start.tomcat.StartDirectServer.main(args)}.
 * If hook installation fails on a modern container where delegation was explicitly requested,
 * launch aborts immediately (fail-fast) rather than silently falling back to child-first loading.
 * On legacy Tomcat 7 containers (such as NC 6.5) where {@code ConfigFileLoader} does not exist,
 * degrades cleanly and delegates straight to the target main class.</p>
 */
public final class UapDebugBootstrapMain {

    private static final String CONFIG_FILE_LOADER_CLASS = "org.apache.tomcat.util.file.ConfigFileLoader";
    private static final String PARALLEL_LOADER_CLASS = "org.apache.catalina.loader.ParallelWebappClassLoader";
    private static final String CATALINA_SOURCE_CLASS = "org.apache.catalina.startup.CatalinaBaseConfigurationSource";

    private UapDebugBootstrapMain() {
    }

    public static void main(String[] args) throws Throwable {
        installHooksOrFail();
        String targetMain = System.getProperty(
                UapRuntimeConstants.PROP_TARGET_MAIN,
                UapRuntimeConstants.DEFAULT_TARGET_MAIN
        );
        if (targetMain == null || targetMain.trim().isEmpty()) {
            targetMain = UapRuntimeConstants.DEFAULT_TARGET_MAIN;
        }
        invokeTargetMain(targetMain.trim(), args);
    }

    static boolean installHooksOrFail() {
        Set<String> delegateApps = UapRuntimeConstants.parseAppList(
                System.getProperty(UapRuntimeConstants.PROP_DELEGATE_APPS)
        );
        if (delegateApps.isEmpty()) {
            return false;
        }
        if (!hasModernTomcatApis()) {
            System.out.println("[YonDevTools] Legacy Tomcat container detected (no ConfigFileLoader); "
                    + "launching UAP server directly without context hook.");
            return false;
        }
        File homeDir = resolveHomeDir();
        Tomcat85HookInstaller.installOrFail(homeDir);
        System.out.println("[YonDevTools] Zero-mutation UAP debug hook active for apps="
                + delegateApps + ", home=" + homeDir.getAbsolutePath());
        return true;
    }

    static boolean hasModernTomcatApis() {
        return isClassPresent(CONFIG_FILE_LOADER_CLASS)
                && isClassPresent(PARALLEL_LOADER_CLASS)
                && isClassPresent(CATALINA_SOURCE_CLASS);
    }

    private static boolean isClassPresent(String className) {
        try {
            Class.forName(className, false, UapDebugBootstrapMain.class.getClassLoader());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static File resolveHomeDir() {
        String configured = System.getProperty(UapRuntimeConstants.PROP_HOME);
        if (configured == null || configured.trim().isEmpty()) {
            configured = System.getProperty("nc.server.location");
        }
        if (configured == null || configured.trim().isEmpty()) {
            configured = System.getProperty("user.dir", ".");
        }
        return new File(configured.trim());
    }

    private static void invokeTargetMain(String className, String[] args) throws Throwable {
        Class<?> targetClass = Class.forName(className);
        Method mainMethod = targetClass.getMethod("main", String[].class);
        try {
            mainMethod.invoke(null, new Object[]{args != null ? args : new String[0]});
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            throw cause != null ? cause : e;
        }
    }
}
