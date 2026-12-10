package com.tanner.base

import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.tanner.bip.config.BipProjectDetector

object YonProjectStackDetector {

    enum class ProjectStack(val displayLabel: String) {
        UAP_CLASSIC("UAP / NC6x / NCC 工程"),
        YONBIP_FLAGSHIP("YonBIP 旗舰版工程"),
        DUAL_STACK("UAP + YonBIP 双栈混合工程"),
        UNDETECTED("未初始化技术栈")
    }

    private data class CachedFlagshipResult(val timestampMs: Long, val isFlagship: Boolean)

    private val FLAGSHIP_CACHE_KEY: Key<CachedFlagshipResult> =
        Key.create("yon.devtools.stack.detector.flagship")
    private const val CACHE_TTL_MS: Long = 10_000L

    @JvmStatic
    fun hasUapModuleOrHome(project: Project?): Boolean {
        if (project == null || project.isDisposed) {
            return false
        }
        val ncHome = UapProjectEnvironment.getInstance(project)?.uapHomePath.orEmpty()
        if (ncHome.isNotBlank()) {
            return true
        }
        return hasAnyUapModule(project)
    }

    @JvmStatic
    fun hasAnyUapModule(project: Project?): Boolean {
        if (project == null || project.isDisposed) {
            return false
        }
        for (module in ModuleManager.getInstance(project).modules) {
            if (module.isDisposed) continue
            val root = ModuleRootUtil.findPrimaryContentRoot(module) ?: continue
            if (root.findFileByRelativePath("META-INF/module.xml") != null) {
                return true
            }
        }
        return false
    }

    @JvmStatic
    fun isBipFlagshipProject(project: Project?): Boolean {
        if (project == null || project.isDisposed) {
            return false
        }
        val settings = com.tanner.bip.config.BipProjectSettings.getInstance(project).state
        if (settings.workbenchUrl.isNotBlank() || settings.ymsHomePath.isNotBlank()) {
            return true
        }
        val now = System.currentTimeMillis()
        val cached = project.getUserData(FLAGSHIP_CACHE_KEY)
        if (cached != null && now - cached.timestampMs <= CACHE_TTL_MS) {
            return cached.isFlagship
        }
        val detected = BipProjectDetector.isFlagshipProject(project)
        project.putUserData(FLAGSHIP_CACHE_KEY, CachedFlagshipResult(now, detected))
        return detected
    }

    @JvmStatic
    fun invalidateCache(project: Project?) {
        project?.putUserData(FLAGSHIP_CACHE_KEY, null)
    }

    @JvmStatic
    fun detectStack(project: Project?): ProjectStack {
        val hasUap = hasUapModuleOrHome(project)
        val hasBip = isBipFlagshipProject(project)
        return when {
            hasUap && hasBip -> ProjectStack.DUAL_STACK
            hasUap -> ProjectStack.UAP_CLASSIC
            hasBip -> ProjectStack.YONBIP_FLAGSHIP
            else -> ProjectStack.UNDETECTED
        }
    }
}
