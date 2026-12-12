package com.tanner.bip.config

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.project.Project
import com.tanner.base.YonDevToolsPaths
import com.tanner.bip.client.BipEndpointResolver
import java.net.URI
import java.nio.file.Path
import java.nio.file.Paths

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

    private var myState = State()

    override fun getState(): State = myState

    override fun loadState(state: State) {
        if (state.envCode.isNotBlank()) {
            state.envCodeExplicitlySet = true
        }
        myState = state
    }

    fun effectiveWorkbenchOrigin(@Suppress("UNUSED_PARAMETER") project: Project? = null): String =
        BipEndpointResolver.normalizeOrigin(myState.workbenchUrl)

    fun effectiveYmsCloudOrigin(@Suppress("UNUSED_PARAMETER") project: Project? = null): String =
        BipEndpointResolver.resolveYmsCloudOrigin(myState.workbenchUrl, myState.ymsCloudUrl)

    fun effectiveYprOrigin(@Suppress("UNUSED_PARAMETER") project: Project? = null): String =
        BipEndpointResolver.resolveYprOrigin(myState.workbenchUrl, myState.ymsCloudUrl, myState.yprUrl)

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

    fun isPlatformConfigured(project: Project): Boolean {
        return effectiveWorkbenchOrigin(project).isNotBlank() &&
            myState.accessKey.isNotBlank() &&
            BipCredentialStore.getAccessSecret(project).isNotBlank()
    }

    companion object {
        const val DEFAULT_SERVER_PORT: Int = 62871
        const val DEFAULT_MAVEN_REPO_DOMAIN: String = "https://repo.yyrd.com"
        const val DEFAULT_NPM_REGISTRY_URL: String = "https://repo.yyrd.com/artifactory/api/npm/ynpm-all/"
        const val DEFAULT_YPR_CTL_VERSION: String = "1.0.0-RELEASE"

        private val PUBLIC_CLOUD_HOST_SUFFIXES = listOf(
            ".yonyoucloud.com",
            ".yyuap.com",
            ".diwork.com",
            ".yonbip.com"
        )

        @JvmStatic
        fun getInstance(project: Project): BipProjectSettings =
            project.getService(BipProjectSettings::class.java)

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
    }
}
