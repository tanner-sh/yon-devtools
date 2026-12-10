package com.tanner.base

import com.intellij.openapi.module.Module
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.vfs.VirtualFile

/**
 * Resolves module content roots through the public IntelliJ workspace-model API.
 */
object ModuleRootUtil {

    @JvmStatic
    fun findPrimaryContentRoot(module: Module): VirtualFile? {
        val roots = ModuleRootManager.getInstance(module).contentRoots
        if (roots.isEmpty()) {
            return null
        }
        for (root in roots) {
            if (root.findFileByRelativePath("META-INF/module.xml") != null) {
                return root
            }
        }
        return roots[0]
    }
}
