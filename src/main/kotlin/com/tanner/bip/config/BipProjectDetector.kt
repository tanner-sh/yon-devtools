package com.tanner.bip.config

import com.intellij.openapi.project.Project
import com.tanner.base.YonDevToolsPaths
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

object BipProjectDetector {

    private val FLAGSHIP_POM_MARKERS = listOf(
        "yonbip-eco-parent",
        "yms-module-maven-plugin",
        "iuap-2nd-party",
        "com.yonyou.iuap"
    )

    @JvmStatic
    fun isFlagshipProject(project: Project?): Boolean {
        if (project == null || project.isDisposed) {
            return false
        }
        val settings = BipProjectSettings.getInstance(project).state
        if (settings.workbenchUrl.isNotBlank() || settings.ymsHomePath.isNotBlank()) {
            return true
        }
        val basePath = project.basePath ?: return false
        return isFlagshipDirectory(Paths.get(basePath))
    }

    @JvmStatic
    fun isFlagshipDirectory(root: Path): Boolean {
        if (!root.exists() || !root.isDirectory()) {
            return false
        }
        val workDir = YonDevToolsPaths.projectWorkDir(root)
        if (root.resolve("yonbuilder.json").isRegularFile() ||
            workDir.resolve("maven").isDirectory() ||
            workDir.resolve("yms").isDirectory() ||
            root.resolve(YonDevToolsPaths.LEGACY_YONCODE_DIR_NAME).isDirectory() ||
            root.resolve(YonDevToolsPaths.DISKS_DIR_NAME).isDirectory() ||
            root.resolve(YonDevToolsPaths.DEFAULT_YMS_HOME_DIR_NAME).isDirectory()
        ) {
            return true
        }
        val rootPom = root.resolve("pom.xml")
        if (pomContainsFlagshipMarker(rootPom)) {
            return true
        }
        return try {
            Files.list(root).use { children ->
                children.filter { it.isDirectory() }
                    .anyMatch { sub ->
                        sub.resolve("yonbuilder.json").isRegularFile() ||
                            pomContainsFlagshipMarker(sub.resolve("pom.xml"))
                    }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun pomContainsFlagshipMarker(pomPath: Path): Boolean {
        if (!pomPath.isRegularFile()) {
            return false
        }
        return try {
            val text = Files.readString(pomPath, StandardCharsets.UTF_8)
            FLAGSHIP_POM_MARKERS.any { text.contains(it) }
        } catch (_: Exception) {
            false
        }
    }
}
