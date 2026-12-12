package com.tanner.uap.runtime;

import org.apache.catalina.startup.CatalinaBaseConfigurationSource;
import org.apache.tomcat.util.file.ConfigFileLoader;
import org.apache.tomcat.util.file.ConfigurationSource;

import java.io.File;

/**
 * Isolated installer for Tomcat 8.5 / 9 ({@link ConfigFileLoader}).
 * Kept in a separate class so {@link UapDebugBootstrapMain} never loads Tomcat 8.5+
 * classes on legacy Tomcat 7 (NC 6.5) runtimes.
 */
final class Tomcat85HookInstaller {

    private Tomcat85HookInstaller() {
    }

    /**
     * Installs {@link DelegatingContextConfigSource} into Tomcat's {@link ConfigFileLoader}.
     *
     * @throws IllegalStateException if {@link ConfigFileLoader} was already initialized with a
     *                               different {@link ConfigurationSource} and cannot be hooked safely.
     */
    static void installOrFail(File homeDir) {
        ConfigurationSource delegate = new CatalinaBaseConfigurationSource(homeDir, null);
        DelegatingContextConfigSource wrapped = new DelegatingContextConfigSource(delegate);
        ConfigFileLoader.setSource(wrapped);
        ConfigurationSource active = ConfigFileLoader.getSource();
        if (!(active instanceof DelegatingContextConfigSource)) {
            String activeDesc = active != null ? active.getClass().getName() : "null";
            throw new IllegalStateException(
                    "[YonDevTools] Failed to install zero-mutation Tomcat ConfigFileLoader hook: "
                            + "ConfigFileLoader was already initialized with " + activeDesc
                            + ". Aborting launch to avoid silently falling back to default child-first classloading."
            );
        }
    }
}
