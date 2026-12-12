package com.tanner.bip.config

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.JDOMUtil
import com.intellij.util.xmlb.XmlSerializer
import com.tanner.base.YonDevToolsPaths
import com.tanner.bip.client.BipEndpointResolver
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.isRegularFile

@State(
    name = "YonBipSettings",
    storages = [Storage("\$PROJECT_CONFIG_DIR\$/${YonDevToolsPaths.PROJECT_STATE_STORAGE_FILE}")]
)
class BipProjectSettings : PersistentStateComponent<BipProjectSettings.State> {

    data class State(
        var workbenchUrl: String = "",
        var ymsCloudUrl: String = "",
        var yprUrl: String = "",
        var accessKey: String = "",
        var envCode: String = "dev",
        var envCodeExplicitlySet: Boolean = false,
        var ymsHomePath: String = "",
        var ymsVersion: String = "",
        var ymsModulePluginVersion: String = "8.3.1-SNAPSHOT",
        var serverBindAddress: String = "",
        var serverBindAddressPattern: String = "",
        var serverPort: Int = DEFAULT_SERVER_PORT,
        var mavenRepoDomain: String = "",
        var npmRegistryUrl: String = "",
        var nodeExtraCaCertsPath: String = "",
        var npmSkipSslVerify: Boolean = false,
        var nodeBinDirectoryPath: String = "",
        var chromeExecutablePath: String = "",
        var yprCtlVersion: String = DEFAULT_YPR_CTL_VERSION,
        var yprCtlCustomJarPath: String = "",
        var yprScriptSourceDir: String = "",
        var lastEngineScriptDir: String = "",
        var lastUiMetaExportDir: String = "",
        var lastMetadataExportDir: String = "",
        var lastWebQueryExportFile: String = "",
        var selectedModules: MutableList<String> = mutableListOf(),
        var externalRdbgaEntries: String = ""
    )

    data class VsCodeYdsConfig(
        val workbenchUrl: String,
        val ymsCloudUrl: String,
        val yprUrl: String,
        val envCode: String,
        val accessKey: String,
        val accessSecret: String
    )

    private var myState = State()

    @Volatile
    private var stateLoaded: Boolean = false
    private val legacyMigrationChecked = AtomicBoolean(false)

    override fun getState(): State = myState

    override fun loadState(state: State) {
        stateLoaded = true
        if (state.envCode.isNotBlank()) {
            state.envCodeExplicitlySet = true
        }
        myState = state
    }

    fun migrateFromIdeaDir(ideaDir: Path?): Boolean {
        if (ideaDir == null) return false
        val legacyFile = ideaDir.resolve(YonDevToolsPaths.LEGACY_BIP_STATE_FILE)
        if (!legacyFile.isRegularFile()) return false
        return try {
            if (isComponentPersistedInNewStorage(ideaDir, COMPONENT_NAME)) {
                Files.deleteIfExists(legacyFile)
                return true
            }
            if (!stateLoaded && myState == State()) {
                val root = JDOMUtil.load(legacyFile)
                val comp = when {
                    root.name == "component" -> {
                        val name = root.getAttributeValue("name")
                        if (name == LEGACY_COMPONENT_NAME || name == COMPONENT_NAME) root else null
                    }
                    root.name == LEGACY_COMPONENT_NAME || root.name == COMPONENT_NAME -> root
                    else -> root.getChildren("component").firstOrNull {
                        val name = it.getAttributeValue("name")
                        name == LEGACY_COMPONENT_NAME || name == COMPONENT_NAME
                    }
                } ?: return false
                myState = XmlSerializer.deserialize(comp, State::class.java)
                return true
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun isComponentPersistedInNewStorage(ideaDir: Path, componentName: String): Boolean {
        val newStorage = ideaDir.resolve(YonDevToolsPaths.PROJECT_STATE_STORAGE_FILE)
        if (!newStorage.isRegularFile()) return false
        return try {
            val root = JDOMUtil.load(newStorage)
            root.name == componentName ||
                root.getChildren("component").any { it.getAttributeValue("name") == componentName }
        } catch (_: Exception) {
            false
        }
    }

    private fun migrateLegacyStorageIfNeeded(project: Project) {
        if (!legacyMigrationChecked.compareAndSet(false, true)) return
        val basePath = project.basePath?.takeIf { it.isNotBlank() } ?: return
        migrateFromIdeaDir(Paths.get(basePath, ".idea"))
    }

    fun effectiveWorkbenchOrigin(project: Project? = null): String {
        val own = BipEndpointResolver.normalizeOrigin(myState.workbenchUrl)
        if (own.isNotBlank() || project == null) return own
        hydrateFromVsCodeIfMissing(project)
        return BipEndpointResolver.normalizeOrigin(myState.workbenchUrl)
    }

    fun effectiveYmsCloudOrigin(project: Project? = null): String {
        val own = BipEndpointResolver.resolveYmsCloudOrigin(myState.workbenchUrl, myState.ymsCloudUrl)
        if (own.isNotBlank() || project == null) return own
        hydrateFromVsCodeIfMissing(project)
        return BipEndpointResolver.resolveYmsCloudOrigin(myState.workbenchUrl, myState.ymsCloudUrl)
    }

    fun effectiveYprOrigin(project: Project? = null): String {
        val own = BipEndpointResolver.resolveYprOrigin(myState.workbenchUrl, myState.ymsCloudUrl, myState.yprUrl)
        if (own.isNotBlank() || project == null) return own
        hydrateFromVsCodeIfMissing(project)
        return BipEndpointResolver.resolveYprOrigin(myState.workbenchUrl, myState.ymsCloudUrl, myState.yprUrl)
    }

    fun effectiveMavenRepoDomain(project: Project? = null): String {
        val explicit = myState.mavenRepoDomain.trim()
        val wbOrigin = effectiveWorkbenchOrigin(project)
        return deriveEffectiveMavenRepoDomain(explicit, wbOrigin)
    }

    fun effectiveNpmRegistryUrl(project: Project? = null): String {
        val explicit = myState.npmRegistryUrl.trim()
        val wbOrigin = effectiveWorkbenchOrigin(project)
        return deriveEffectiveNpmRegistryUrl(explicit, wbOrigin)
    }

    fun effectiveYmsHome(project: Project): Path {
        val raw = myState.ymsHomePath.trim()
        val basePath = project.basePath.orEmpty()
        if (raw.isNotEmpty()) {
            val expanded = if (basePath.isNotEmpty()) {
                raw.replace("\${workspaceFolder}", basePath).replace("\$PROJECT_DIR\$", basePath)
            } else {
                raw
            }
            return Paths.get(expanded).normalize()
        }
        return YonDevToolsPaths.defaultYmsHomeDir(Paths.get(basePath.ifEmpty { "." })).normalize()
    }

    fun hydrateFromVsCodeIfMissing(project: Project): Boolean {
        val vs = readVsCodeYdsConfig(project) ?: return false
        var changed = false
        if (myState.workbenchUrl.isBlank() && vs.workbenchUrl.isNotBlank()) {
            myState.workbenchUrl = vs.workbenchUrl
            changed = true
        }
        if (myState.ymsCloudUrl.isBlank() && vs.ymsCloudUrl.isNotBlank()) {
            myState.ymsCloudUrl = vs.ymsCloudUrl
            changed = true
        }
        if (myState.yprUrl.isBlank() && vs.yprUrl.isNotBlank()) {
            myState.yprUrl = vs.yprUrl
            changed = true
        }
        if ((!myState.envCodeExplicitlySet || myState.envCode.isBlank()) && vs.envCode.isNotBlank()) {
            myState.envCode = vs.envCode
            myState.envCodeExplicitlySet = true
            changed = true
        }
        if (myState.accessKey.isBlank() && vs.accessKey.isNotBlank()) {
            myState.accessKey = vs.accessKey
            changed = true
        }
        return changed
    }

    fun isPlatformConfigured(project: Project): Boolean {
        hydrateFromVsCodeIfMissing(project)
        return effectiveWorkbenchOrigin(project).isNotBlank() &&
            myState.accessKey.isNotBlank() &&
            BipCredentialStore.getAccessSecret(project).isNotBlank()
    }

    companion object {
        private const val LEGACY_COMPONENT_NAME = "YonBipEnvSetting"
        private const val COMPONENT_NAME = "YonBipSettings"

        const val DEFAULT_SERVER_PORT: Int = 62871
        const val DEFAULT_MAVEN_REPO_DOMAIN: String = "https://repo.yyrd.com"
        const val DEFAULT_NPM_REGISTRY_URL: String = "https://repo.yyrd.com/artifactory/api/npm/ynpm-all/"
        const val DEFAULT_YPR_CTL_VERSION: String = "1.0-SNAPSHOT"

        private val PUBLIC_CLOUD_HOST_SUFFIXES = listOf(
            ".yonyoucloud.com",
            ".yyuap.com",
            ".diwork.com",
            ".yonbip.com"
        )

        @JvmStatic
        fun getInstance(project: Project): BipProjectSettings {
            val instance = project.getService(BipProjectSettings::class.java)
            instance.migrateLegacyStorageIfNeeded(project)
            return instance
        }

        @JvmStatic
        fun isPublicCloudOrigin(originUrl: String?): Boolean {
            val normalized = BipEndpointResolver.normalizeOrigin(originUrl.orEmpty())
            if (normalized.isBlank()) return false
            val host = runCatching { URI.create(normalized).host?.lowercase() }.getOrNull().orEmpty()
            return PUBLIC_CLOUD_HOST_SUFFIXES.any { suffix ->
                host == suffix.removePrefix(".") || host.endsWith(suffix)
            }
        }

        /**
         * On private-cloud / on-premise YonBIP environments (e.g. `http://192.0.2.10`), Artifactory
         * is hosted directly on `{workbenchOrigin}/artifactory/repository/`.
         * On Yonyou public cloud (`*.yonyoucloud.com`), artifacts live on `https://repo.yyrd.com`.
         */
        @JvmStatic
        fun deriveEffectiveMavenRepoDomain(explicitDomain: String?, workbenchOrigin: String?): String {
            val cleanExplicit = explicitDomain?.trim().orEmpty()
            val cleanWb = BipEndpointResolver.normalizeOrigin(workbenchOrigin.orEmpty())
            if (cleanExplicit.isNotEmpty()) {
                if (cleanExplicit.trimEnd('/') == DEFAULT_MAVEN_REPO_DOMAIN &&
                    cleanWb.isNotEmpty() && !isPublicCloudOrigin(cleanWb)
                ) {
                    return cleanWb
                }
                return cleanExplicit
            }
            if (cleanWb.isNotEmpty() && !isPublicCloudOrigin(cleanWb)) {
                return cleanWb
            }
            return DEFAULT_MAVEN_REPO_DOMAIN
        }

        @JvmStatic
        fun deriveEffectiveNpmRegistryUrl(explicitRegistry: String?, workbenchOrigin: String?): String {
            val cleanExplicit = explicitRegistry?.trim().orEmpty()
            if (cleanExplicit.isNotEmpty()) {
                return cleanExplicit
            }
            val cleanWb = BipEndpointResolver.normalizeOrigin(workbenchOrigin.orEmpty())
            if (cleanWb.isNotEmpty() && !isPublicCloudOrigin(cleanWb)) {
                return "$cleanWb/artifactory/api/npm/ynpm-all/"
            }
            return DEFAULT_NPM_REGISTRY_URL
        }

        @JvmStatic
        fun readVsCodeYdsConfig(project: Project): VsCodeYdsConfig? {
            val basePath = project.basePath ?: return null
            val vsSettings = Paths.get(basePath, ".vscode", "settings.json")
            if (!vsSettings.isRegularFile()) return null
            return parseVsCodeYdsJson(runCatching { Files.readString(vsSettings, StandardCharsets.UTF_8) }.getOrNull())
        }

        @JvmStatic
        fun parseVsCodeYdsJson(rawJson: String?): VsCodeYdsConfig? {
            if (rawJson.isNullOrBlank()) return null
            return try {
                val obj: JsonObject = JsonParser.parseString(rawJson).asJsonObject
                fun str(key: String): String =
                    obj.get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString?.trim().orEmpty()
                val wb = str("yds.workbenchUrl")
                val cloud = str("yds.ymscloudUrl")
                val ak = str("yds.accessKey")
                if (wb.isEmpty() && cloud.isEmpty() && ak.isEmpty()) return null
                VsCodeYdsConfig(
                    workbenchUrl = wb,
                    ymsCloudUrl = cloud,
                    yprUrl = str("yds.yprUrl"),
                    envCode = str("yds.env").ifBlank { "dev" },
                    accessKey = ak,
                    accessSecret = str("yds.accessSecret")
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}
