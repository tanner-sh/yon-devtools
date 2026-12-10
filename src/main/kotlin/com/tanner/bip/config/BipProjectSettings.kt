package com.tanner.bip.config

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.project.Project
import com.tanner.bip.client.BipEndpointResolver
import java.nio.file.Path
import java.nio.file.Paths

@State(
    name = "YonBipEnvSetting",
    storages = [Storage("\$PROJECT_CONFIG_DIR\$/bipEnvSetting.xml")]
)
class BipProjectSettings : PersistentStateComponent<BipProjectSettings.State> {

    data class State(
        var workbenchUrl: String = "",
        var ymsCloudUrl: String = "",
        var yprUrl: String = "",
        var accessKey: String = "",
        var envCode: String = "dev",
        var ymsHomePath: String = "",
        var ymsVersion: String = "",
        var ymsModulePluginVersion: String = "8.3.1-SNAPSHOT",
        var serverBindAddress: String = "",
        var serverBindAddressPattern: String = "",
        var serverPort: Int = DEFAULT_SERVER_PORT,
        var mavenRepoDomain: String = DEFAULT_MAVEN_REPO_DOMAIN,
        var npmRegistryUrl: String = DEFAULT_NPM_REGISTRY_URL,
        var nodeBinDirectoryPath: String = "",
        var chromeExecutablePath: String = "",
        var yprCtlVersion: String = DEFAULT_YPR_CTL_VERSION,
        var yprCtlCustomJarPath: String = "",
        var selectedModules: MutableList<String> = mutableListOf(),
        var externalRdbgaEntries: String = ""
    )

    private var myState = State()

    override fun getState(): State = myState

    override fun loadState(state: State) {
        myState = state
    }

    fun effectiveWorkbenchOrigin(): String =
        BipEndpointResolver.normalizeOrigin(myState.workbenchUrl)

    fun effectiveYmsCloudOrigin(): String =
        BipEndpointResolver.resolveYmsCloudOrigin(myState.workbenchUrl, myState.ymsCloudUrl)

    fun effectiveYprOrigin(): String =
        BipEndpointResolver.resolveYprOrigin(myState.workbenchUrl, myState.ymsCloudUrl, myState.yprUrl)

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
        return Paths.get(basePath.ifEmpty { "." }, "yms-home").normalize()
    }

    fun isPlatformConfigured(project: Project): Boolean {
        return effectiveWorkbenchOrigin().isNotBlank() &&
            myState.accessKey.isNotBlank() &&
            BipCredentialStore.getAccessSecret(project).isNotBlank()
    }

    companion object {
        const val DEFAULT_SERVER_PORT: Int = 62871
        const val DEFAULT_MAVEN_REPO_DOMAIN: String = "https://repo.yyrd.com"
        const val DEFAULT_NPM_REGISTRY_URL: String = "https://repo.yyrd.com/artifactory/api/npm/ynpm-all/"
        const val DEFAULT_YPR_CTL_VERSION: String = "1.0.0-RELEASE"

        @JvmStatic
        fun getInstance(project: Project): BipProjectSettings =
            project.getService(BipProjectSettings::class.java)
    }
}
