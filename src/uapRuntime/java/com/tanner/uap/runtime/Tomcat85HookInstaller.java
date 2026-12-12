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

    static boolean install(File homeDir) {
        ConfigurationSource delegate = new CatalinaBaseConfigurationSource(homeDir, null);
        DelegatingContextConfigSource wrapped = new DelegatingContextConfigSource(delegate);
        ConfigFileLoader.setSource(wrapped);
        return ConfigFileLoader.getSource() == wrapped;
    }
}
