package com.tanner.base

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.JDOMUtil
import com.intellij.openapi.util.text.StringUtil
import org.jdom.Element
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

@State(
    name = "YonUapSettings",
    storages = [Storage(value = "\$PROJECT_CONFIG_DIR\$/" + YonDevToolsPaths.PROJECT_STATE_STORAGE_FILE)]
)
class UapProjectEnvironment : PersistentStateComponent<Element> {

    var uapHomePath: String = ""
        get() = blankToEmpty(field)

    var uapVersion: String = ""
        get() = blankToEmpty(field)

    var ex_modules: String = ""
        get() = blankToEmpty(field)

    var must_modules: String = ""
        get() = blankToEmpty(field)

    var connected_data_source: String = ""
        get() = blankToEmpty(field)

    var nccloudJar: String = ""
        get() = blankToEmpty(field)

    var ncchrJAR: String = ""
        get() = blankToEmpty(field)

    var lastPatcherPath: String = ""
        get() = blankToEmpty(field)

    var lastScriptExportPath: String = ""
        get() = blankToEmpty(field)

    var lastDataDictExportPath: String = ""
        get() = blankToEmpty(field)

    var developer: String = ""
        get() = blankToEmpty(field)

    /**
     * When true (default), UAP classpath sync & debug launch never move or delete any file in NC Home.
     * Instead, target webapp WEB-INF/{classes,lib} are referenced in place and parent-first + dedup
     * classloading is injected purely in memory for the debugged process.
     */
    var zeroMutationMode: Boolean = true

    /**
     * Target hotwebs application name for classpath scoping and debug delegation (e.g. "nccloud" or "fbip").
     * Blank means auto-detect from [UapHomeProfileDetector].
     */
    var activeWebApp: String = ""
        get() = blankToEmpty(field)

    /**
     * Snapshot of the Home / WebApp / mode that most recently completed project library sync successfully.
     * Used by pre-launch consistency checks to block launches when the user switched apps/Home and chose
     * "sync later".
     */
    var lastSyncedHomePath: String = ""
        get() = blankToEmpty(field)

    var lastSyncedWebApp: String = ""
        get() = blankToEmpty(field)

    var lastSyncedZeroMutationMode: String = ""
        get() = blankToEmpty(field)

    @Volatile
    private var stateLoaded = false
    private val legacyMigrationChecked = AtomicBoolean(false)

    override fun getState(): Element? {
        val element = Element(COMPONENT_NAME)
        element.setAttribute(ATTR_UAPHOME_PATH, uapHomePath)
        element.setAttribute(ATTR_UAPVERSION, uapVersion)
        element.setAttribute(ATTR_EX_MODULES, ex_modules)
        element.setAttribute(ATTR_MUST_MODULES, must_modules)
        element.setAttribute(ATTR_CONNECTED_DATA_SOURCE, connected_data_source)
        element.setAttribute(ATTR_NCCLOUDJAR, nccloudJar)
        element.setAttribute(ATTR_NCCHRJAR, ncchrJAR)
        element.setAttribute(ATTR_LASTPATCHERPATH, lastPatcherPath)
        element.setAttribute(ATTR_LAST_SCRIPT_EXPORT_PATH, lastScriptExportPath)
        element.setAttribute(ATTR_LAST_DATA_DICT_EXPORT_PATH, lastDataDictExportPath)
        element.setAttribute(ATTR_DEVELOPER, developer)
        element.setAttribute(ATTR_ZERO_MUTATION_MODE, zeroMutationMode.toString())
        element.setAttribute(ATTR_ACTIVE_WEB_APP, activeWebApp)
        element.setAttribute(ATTR_LAST_SYNCED_HOME_PATH, lastSyncedHomePath)
        element.setAttribute(ATTR_LAST_SYNCED_WEB_APP, lastSyncedWebApp)
        element.setAttribute(ATTR_LAST_SYNCED_ZERO_MUTATION_MODE, lastSyncedZeroMutationMode)
        return element
    }

    override fun loadState(element: Element) {
        this.stateLoaded = true
        applyAttributesFromElement(element)
    }

    private fun applyAttributesFromElement(element: Element) {
        this.uapHomePath = attrOrEmpty(element, ATTR_UAPHOME_PATH)
        this.uapVersion = attrOrEmpty(element, ATTR_UAPVERSION)
        this.ex_modules = attrOrEmpty(element, ATTR_EX_MODULES)
        this.must_modules = attrOrEmpty(element, ATTR_MUST_MODULES)
        val ds = element.getAttributeValue(ATTR_CONNECTED_DATA_SOURCE)
            ?: element.getAttributeValue(LEGACY_ATTR_CONNECTD_DATA_SOURCE)
        this.connected_data_source = ds ?: ""
        this.nccloudJar = attrOrEmpty(element, ATTR_NCCLOUDJAR)
        this.ncchrJAR = attrOrEmpty(element, ATTR_NCCHRJAR)
        this.lastPatcherPath = attrOrEmpty(element, ATTR_LASTPATCHERPATH)
        this.lastScriptExportPath = attrOrEmpty(element, ATTR_LAST_SCRIPT_EXPORT_PATH)
        this.lastDataDictExportPath = attrOrEmpty(element, ATTR_LAST_DATA_DICT_EXPORT_PATH)
        this.developer = attrOrEmpty(element, ATTR_DEVELOPER)
        val zeroMutationAttr = element.getAttributeValue(ATTR_ZERO_MUTATION_MODE)
        this.zeroMutationMode = if (zeroMutationAttr == null || zeroMutationAttr.isBlank()) {
            true
        } else {
            zeroMutationAttr.toBoolean()
        }
        this.activeWebApp = attrOrEmpty(element, ATTR_ACTIVE_WEB_APP)
        this.lastSyncedHomePath = attrOrEmpty(element, ATTR_LAST_SYNCED_HOME_PATH)
        this.lastSyncedWebApp = attrOrEmpty(element, ATTR_LAST_SYNCED_WEB_APP)
        this.lastSyncedZeroMutationMode = attrOrEmpty(element, ATTR_LAST_SYNCED_ZERO_MUTATION_MODE)
    }

    private fun migrateLegacyStorageIfNeeded(project: Project) {
        if (!legacyMigrationChecked.compareAndSet(false, true)) {
            return
        }
        val basePath = project.basePath
        if (basePath == null || StringUtil.isEmptyOrSpaces(basePath)) {
            return
        }
        migrateFromIdeaDir(Path.of(basePath, ".idea"))
    }

    fun migrateFromIdeaDir(ideaDir: Path?): Boolean {
        if (ideaDir == null) {
            return false
        }
        val legacyFile = ideaDir.resolve(YonDevToolsPaths.LEGACY_UAP_STATE_FILE)
        if (!Files.isRegularFile(legacyFile)) {
            return false
        }
        try {
            if (isComponentPersistedInNewStorage(ideaDir, COMPONENT_NAME)) {
                Files.deleteIfExists(legacyFile)
                return true
            }
            if (!stateLoaded && !hasAnyConfiguredState()) {
                val root = JDOMUtil.load(legacyFile)
                val comp = findLegacyComponentElement(root) ?: return false
                applyAttributesFromElement(comp)
                return true
            }
            return false
        } catch (ignored: Exception) {
            return false
        }
    }

    private fun hasAnyConfiguredState(): Boolean {
        return !StringUtil.isEmptyOrSpaces(uapHomePath)
                || !StringUtil.isEmptyOrSpaces(uapVersion)
                || !StringUtil.isEmptyOrSpaces(lastPatcherPath)
                || !StringUtil.isEmptyOrSpaces(developer)
    }

    fun mostRecentExportPath(): String {
        if (!StringUtil.isEmptyOrSpaces(lastPatcherPath)) {
            return lastPatcherPath
        }
        if (!StringUtil.isEmptyOrSpaces(lastScriptExportPath)) {
            return lastScriptExportPath
        }
        return lastDataDictExportPath
    }

    companion object {
        private const val LEGACY_COMPONENT_NAME = "NccEnvSetting"
        private const val COMPONENT_NAME = "YonUapSettings"

        private const val ATTR_UAPHOME_PATH = "uapHomePath"
        private const val ATTR_UAPVERSION = "uapVersion"
        private const val ATTR_EX_MODULES = "ex_modules"
        private const val ATTR_MUST_MODULES = "must_modules"
        private const val ATTR_CONNECTED_DATA_SOURCE = "connectedDataSource"
        private const val LEGACY_ATTR_CONNECTD_DATA_SOURCE = "connectd_data_source"
        private const val ATTR_NCCLOUDJAR = "nccloudJar"
        private const val ATTR_NCCHRJAR = "ncchrJar"
        private const val ATTR_LASTPATCHERPATH = "lastPatcherPath"
        private const val ATTR_LAST_SCRIPT_EXPORT_PATH = "lastScriptExportPath"
        private const val ATTR_LAST_DATA_DICT_EXPORT_PATH = "lastDataDictExportPath"
        private const val ATTR_DEVELOPER = "developer"
        private const val ATTR_ZERO_MUTATION_MODE = "zeroMutationMode"
        private const val ATTR_ACTIVE_WEB_APP = "activeWebApp"
        private const val ATTR_LAST_SYNCED_HOME_PATH = "lastSyncedHomePath"
        private const val ATTR_LAST_SYNCED_WEB_APP = "lastSyncedWebApp"
        private const val ATTR_LAST_SYNCED_ZERO_MUTATION_MODE = "lastSyncedZeroMutationMode"

        @JvmStatic
        fun getInstance(project: Project?): UapProjectEnvironment? {
            if (project == null || project.isDisposed) {
                return null
            }
            val instance: UapProjectEnvironment? = project.getService(UapProjectEnvironment::class.java)
            instance?.migrateLegacyStorageIfNeeded(project)
            return instance
        }

        private fun blankToEmpty(value: String?): String {
            return if (value == null || StringUtil.isEmptyOrSpaces(value)) "" else value
        }

        private fun attrOrEmpty(element: Element, attrName: String): String {
            return element.getAttributeValue(attrName) ?: ""
        }

        private fun isComponentPersistedInNewStorage(ideaDir: Path, componentName: String): Boolean {
            val newStorage = ideaDir.resolve(YonDevToolsPaths.PROJECT_STATE_STORAGE_FILE)
            if (!Files.isRegularFile(newStorage)) {
                return false
            }
            try {
                val root = JDOMUtil.load(newStorage)
                if (componentName == root.name) {
                    return true
                }
                for (child in root.getChildren("component")) {
                    if (componentName == child.getAttributeValue("name")) {
                        return true
                    }
                }
                return false
            } catch (ignored: Exception) {
                return false
            }
        }

        private fun findLegacyComponentElement(root: Element?): Element? {
            if (root == null) {
                return null
            }
            if (LEGACY_COMPONENT_NAME == root.name || COMPONENT_NAME == root.name) {
                return root
            }
            if ("component" == root.name) {
                val name = root.getAttributeValue("name")
                return if (LEGACY_COMPONENT_NAME == name || COMPONENT_NAME == name) root else null
            }
            for (child in root.getChildren("component")) {
                val name = child.getAttributeValue("name")
                if (LEGACY_COMPONENT_NAME == name || COMPONENT_NAME == name) {
                    return child
                }
            }
            return null
        }
    }
}
