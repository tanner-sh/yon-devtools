package com.tanner.base;

import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.JDOMUtil;
import com.intellij.openapi.util.text.StringUtil;
import org.jdom.Element;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

@State(
        name = "YonUapSettings",
        storages = {@Storage(value = "$PROJECT_CONFIG_DIR$/" + YonDevToolsPaths.PROJECT_STATE_STORAGE_FILE)}
)
public class UapProjectEnvironment implements PersistentStateComponent<Element> {

    private static final String LEGACY_COMPONENT_NAME = "NccEnvSetting";
    private static final String COMPONENT_NAME = "YonUapSettings";

    private static final String ATTR_UAPHOME_PATH = "uapHomePath";
    private static final String ATTR_UAPVERSION = "uapVersion";
    private static final String ATTR_EX_MODULES = "ex_modules";
    private static final String ATTR_MUST_MODULES = "must_modules";
    private static final String ATTR_CONNECTED_DATA_SOURCE = "connectedDataSource";
    private static final String LEGACY_ATTR_CONNECTD_DATA_SOURCE = "connectd_data_source";
    private static final String ATTR_NCCLOUDJAR = "nccloudJar";
    private static final String ATTR_NCCHRJAR = "ncchrJar";
    private static final String ATTR_LASTPATCHERPATH = "lastPatcherPath";
    private static final String ATTR_LAST_SCRIPT_EXPORT_PATH = "lastScriptExportPath";
    private static final String ATTR_LAST_DATA_DICT_EXPORT_PATH = "lastDataDictExportPath";
    private static final String ATTR_DEVELOPER = "developer";

    private String uapHomePath;
    private String uapVersion;
    private String ex_modules;
    private String must_modules;
    private String connected_data_source;
    private String nccloudJar;
    private String ncchrJAR;
    private String lastPatcherPath;
    private String lastScriptExportPath;
    private String lastDataDictExportPath;
    private String developer;

    private volatile boolean stateLoaded;
    private final AtomicBoolean legacyMigrationChecked = new AtomicBoolean(false);

    public UapProjectEnvironment() {
    }

    public static UapProjectEnvironment getInstance(Project project) {
        if (project == null || project.isDisposed()) {
            return null;
        }
        UapProjectEnvironment instance = project.getService(UapProjectEnvironment.class);
        if (instance != null) {
            instance.migrateLegacyStorageIfNeeded(project);
        }
        return instance;
    }

    @Nullable
    @Override
    public Element getState() {
        Element element = new Element(COMPONENT_NAME);
        element.setAttribute(ATTR_UAPHOME_PATH, getUapHomePath());
        element.setAttribute(ATTR_UAPVERSION, getUapVersion());
        element.setAttribute(ATTR_EX_MODULES, getEx_modules());
        element.setAttribute(ATTR_MUST_MODULES, getMust_modules());
        element.setAttribute(ATTR_CONNECTED_DATA_SOURCE, getConnected_data_source());
        element.setAttribute(ATTR_NCCLOUDJAR, getNccloudJar());
        element.setAttribute(ATTR_NCCHRJAR, getNcchrJAR());
        element.setAttribute(ATTR_LASTPATCHERPATH, getLastPatcherPath());
        element.setAttribute(ATTR_LAST_SCRIPT_EXPORT_PATH, getLastScriptExportPath());
        element.setAttribute(ATTR_LAST_DATA_DICT_EXPORT_PATH, getLastDataDictExportPath());
        element.setAttribute(ATTR_DEVELOPER, getDeveloper());
        return element;
    }

    @Override
    public void loadState(@NotNull Element element) {
        this.stateLoaded = true;
        applyAttributesFromElement(element);
    }

    private void applyAttributesFromElement(@NotNull Element element) {
        this.setUapHomePath(attrOrEmpty(element, ATTR_UAPHOME_PATH));
        this.setUapVersion(attrOrEmpty(element, ATTR_UAPVERSION));
        this.setEx_modules(attrOrEmpty(element, ATTR_EX_MODULES));
        this.setMust_modules(attrOrEmpty(element, ATTR_MUST_MODULES));
        String ds = element.getAttributeValue(ATTR_CONNECTED_DATA_SOURCE);
        if (ds == null) {
            ds = element.getAttributeValue(LEGACY_ATTR_CONNECTD_DATA_SOURCE);
        }
        this.setConnected_data_source(ds == null ? "" : ds);
        this.setNccloudJar(attrOrEmpty(element, ATTR_NCCLOUDJAR));
        this.setNcchrJAR(attrOrEmpty(element, ATTR_NCCHRJAR));
        this.setLastPatcherPath(attrOrEmpty(element, ATTR_LASTPATCHERPATH));
        this.setLastScriptExportPath(attrOrEmpty(element, ATTR_LAST_SCRIPT_EXPORT_PATH));
        this.setLastDataDictExportPath(attrOrEmpty(element, ATTR_LAST_DATA_DICT_EXPORT_PATH));
        this.setDeveloper(attrOrEmpty(element, ATTR_DEVELOPER));
    }

    private static String attrOrEmpty(Element element, String attrName) {
        String val = element.getAttributeValue(attrName);
        return val == null ? "" : val;
    }

    private void migrateLegacyStorageIfNeeded(Project project) {
        if (!legacyMigrationChecked.compareAndSet(false, true)) {
            return;
        }
        String basePath = project.getBasePath();
        if (StringUtil.isEmptyOrSpaces(basePath)) {
            return;
        }
        migrateFromIdeaDir(Path.of(basePath, ".idea"));
    }

    public boolean migrateFromIdeaDir(Path ideaDir) {
        if (ideaDir == null) {
            return false;
        }
        Path legacyFile = ideaDir.resolve(YonDevToolsPaths.LEGACY_UAP_STATE_FILE);
        if (!Files.isRegularFile(legacyFile)) {
            return false;
        }
        try {
            if (isComponentPersistedInNewStorage(ideaDir, COMPONENT_NAME)) {
                Files.deleteIfExists(legacyFile);
                return true;
            }
            if (!stateLoaded && !hasAnyConfiguredState()) {
                Element root = JDOMUtil.load(legacyFile);
                Element comp = findLegacyComponentElement(root);
                if (comp == null) {
                    return false;
                }
                applyAttributesFromElement(comp);
                return true;
            }
            return false;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean isComponentPersistedInNewStorage(Path ideaDir, String componentName) {
        Path newStorage = ideaDir.resolve(YonDevToolsPaths.PROJECT_STATE_STORAGE_FILE);
        if (!Files.isRegularFile(newStorage)) {
            return false;
        }
        try {
            Element root = JDOMUtil.load(newStorage);
            if (componentName.equals(root.getName())) {
                return true;
            }
            for (Element child : root.getChildren("component")) {
                if (componentName.equals(child.getAttributeValue("name"))) {
                    return true;
                }
            }
            return false;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static Element findLegacyComponentElement(Element root) {
        if (root == null) {
            return null;
        }
        if (LEGACY_COMPONENT_NAME.equals(root.getName()) || COMPONENT_NAME.equals(root.getName())) {
            return root;
        }
        if ("component".equals(root.getName())) {
            String name = root.getAttributeValue("name");
            return (LEGACY_COMPONENT_NAME.equals(name) || COMPONENT_NAME.equals(name)) ? root : null;
        }
        for (Element child : root.getChildren("component")) {
            String name = child.getAttributeValue("name");
            if (LEGACY_COMPONENT_NAME.equals(name) || COMPONENT_NAME.equals(name)) {
                return child;
            }
        }
        return null;
    }

    private boolean hasAnyConfiguredState() {
        return !StringUtil.isEmptyOrSpaces(uapHomePath)
                || !StringUtil.isEmptyOrSpaces(uapVersion)
                || !StringUtil.isEmptyOrSpaces(lastPatcherPath)
                || !StringUtil.isEmptyOrSpaces(developer);
    }

    public String mostRecentExportPath() {
        if (!StringUtil.isEmptyOrSpaces(lastPatcherPath)) {
            return lastPatcherPath;
        }
        if (!StringUtil.isEmptyOrSpaces(lastScriptExportPath)) {
            return lastScriptExportPath;
        }
        return getLastDataDictExportPath();
    }

    public String getUapHomePath() {
        return StringUtil.isEmptyOrSpaces(uapHomePath) ? "" : uapHomePath;
    }

    public void setUapHomePath(String uapHomePath) {
        this.uapHomePath = uapHomePath;
    }

    public String getEx_modules() {
        return StringUtil.isEmptyOrSpaces(ex_modules) ? "" : ex_modules;
    }

    public void setEx_modules(String ex_modules) {
        this.ex_modules = ex_modules;
    }

    public String getMust_modules() {
        return StringUtil.isEmptyOrSpaces(must_modules) ? "" : must_modules;
    }

    public void setMust_modules(String must_modules) {
        this.must_modules = must_modules;
    }

    public String getConnected_data_source() {
        return StringUtil.isEmptyOrSpaces(connected_data_source) ? "" : connected_data_source;
    }

    public void setConnected_data_source(String connected_data_source) {
        this.connected_data_source = connected_data_source;
    }

    public String getNccloudJar() {
        return StringUtil.isEmptyOrSpaces(nccloudJar) ? "" : nccloudJar;
    }

    public void setNccloudJar(String nccloudJar) {
        this.nccloudJar = nccloudJar;
    }

    public String getNcchrJAR() {
        return StringUtil.isEmptyOrSpaces(ncchrJAR) ? "" : ncchrJAR;
    }

    public void setNcchrJAR(String ncchrJAR) {
        this.ncchrJAR = ncchrJAR;
    }

    public String getLastPatcherPath() {
        return StringUtil.isEmptyOrSpaces(lastPatcherPath) ? "" : lastPatcherPath;
    }

    public void setLastPatcherPath(String lastPatcherPath) {
        this.lastPatcherPath = lastPatcherPath;
    }

    public String getLastScriptExportPath() {
        return StringUtil.isEmptyOrSpaces(lastScriptExportPath) ? "" : lastScriptExportPath;
    }

    public void setLastScriptExportPath(String lastScriptExportPath) {
        this.lastScriptExportPath = lastScriptExportPath;
    }

    public String getLastDataDictExportPath() {
        return StringUtil.isEmptyOrSpaces(lastDataDictExportPath) ? "" : lastDataDictExportPath;
    }

    public void setLastDataDictExportPath(String lastDataDictExportPath) {
        this.lastDataDictExportPath = lastDataDictExportPath;
    }

    public String getDeveloper() {
        return StringUtil.isEmptyOrSpaces(developer) ? "" : developer;
    }

    public void setDeveloper(String developer) {
        this.developer = developer;
    }

    public String getUapVersion() {
        return StringUtil.isEmptyOrSpaces(uapVersion) ? "" : uapVersion;
    }

    public void setUapVersion(String uapVersion) {
        this.uapVersion = uapVersion;
    }
}
