package com.tanner.base

import com.intellij.openapi.application.Application
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.LibraryOrderEntry
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.roots.libraries.Library
import com.intellij.openapi.roots.libraries.LibraryTable
import com.intellij.openapi.roots.libraries.LibraryTablesRegistrar

@Service(Service.Level.PROJECT)
class ProjectManager {

    fun getAllModule(project: Project): Array<Module> {
        return ModuleManager.getInstance(project).modules
    }

    fun getModule(project: Project, moduleName: String): Module? {
        return ModuleManager.getInstance(project).findModuleByName(moduleName)
    }

    @Throws(BusinessException::class)
    fun getProjectLibraries(project: Project): Array<Library> {
        val list = ClassPathConstantUtil.getNCLibrary()
        val libraries = ArrayList<Library>()
        val libraryTable = getLibraryTable(project)
        for (libName in list) {
            val library = libraryTable.getLibraryByName(libName)
                ?: throw BusinessException(300, "uap libraries缺失！请先到集成配置设置nc类路径\n")
            libraries.add(library)
        }
        return libraries.toTypedArray()
    }

    private fun getLibraryTable(project: Project): LibraryTable {
        return LibraryTablesRegistrar.getInstance().getLibraryTable(project)
    }

    @Throws(BusinessException::class)
    fun setModuleLibrary(project: Project?, module: Module?) {
        if (project == null || module == null) {
            return
        }
        val libraries = getProjectLibraries(project)
        if (libraries.isEmpty()) {
            throw BusinessException("this project is not set uap libraries!")
        }
        val applyDependencies = Runnable {
            if (project.isDisposed || module.isDisposed) {
                return@Runnable
            }
            for (library in libraries) {
                if (!hasLibrary(module, library)) {
                    ModuleRootModificationUtil.addDependency(module, library)
                }
            }
            ensureNcLibraryOrder(module)
        }
        val app: Application? = ApplicationManager.getApplication()
        if (app == null || app.isDispatchThread) {
            applyDependencies.run()
        } else {
            app.invokeAndWait(applyDependencies)
        }
    }

    @Throws(BusinessException::class)
    fun setAllModuleLibrary(project: Project) {
        val modules = getAllModule(project)
        val libraries = getProjectLibraries(project)
        val applyDependencies = Runnable {
            if (project.isDisposed) {
                return@Runnable
            }
            for (module in modules) {
                if (module.isDisposed || ModuleRootUtil.findPrimaryContentRoot(module) == null) {
                    continue
                }
                for (library in libraries) {
                    if (!hasLibrary(module, library)) {
                        ModuleRootModificationUtil.addDependency(module, library)
                    }
                }
                ensureNcLibraryOrder(module)
            }
        }
        val app: Application? = ApplicationManager.getApplication()
        if (app == null || app.isDispatchThread) {
            applyDependencies.run()
        } else {
            app.invokeAndWait(applyDependencies)
        }
    }

    private fun hasLibrary(module: Module, library: Library): Boolean {
        for (entry in ModuleRootManager.getInstance(module).orderEntries) {
            if (entry is LibraryOrderEntry && library == entry.library) {
                return true
            }
        }
        return false
    }

    /**
     * Ensures [ClassPathConstantUtil.PATH_NAME_NCCLOUD] precedes [ClassPathConstantUtil.PATH_NAME_PRODUCT]
     * in existing modules whose dependencies were created under the legacy order.
     */
    private fun ensureNcLibraryOrder(module: Module) {
        val currentEntries = ModuleRootManager.getInstance(module).orderEntries
        val productIdx = currentEntries.indexOfFirst {
            it is LibraryOrderEntry && it.libraryName == ClassPathConstantUtil.PATH_NAME_PRODUCT
        }
        val nccloudIdx = currentEntries.indexOfFirst {
            it is LibraryOrderEntry && it.libraryName == ClassPathConstantUtil.PATH_NAME_NCCLOUD
        }
        if (productIdx < 0 || nccloudIdx < 0 || nccloudIdx < productIdx) {
            return
        }
        ModuleRootModificationUtil.updateModel(module) { model ->
            val entries = model.orderEntries.toMutableList()
            val pIdx = entries.indexOfFirst {
                it is LibraryOrderEntry && it.libraryName == ClassPathConstantUtil.PATH_NAME_PRODUCT
            }
            val nIdx = entries.indexOfFirst {
                it is LibraryOrderEntry && it.libraryName == ClassPathConstantUtil.PATH_NAME_NCCLOUD
            }
            if (pIdx >= 0 && nIdx > pIdx) {
                val nccloudEntry = entries.removeAt(nIdx)
                entries.add(pIdx, nccloudEntry)
                model.rearrangeOrderEntries(entries.toTypedArray())
            }
        }
    }

    fun <T> getService(project: Project?, clazz: Class<T>): T? {
        if (project == null) {
            return null
        }
        val t: T? = try {
            project.getService(clazz)
        } catch (e: Throwable) {
            return null
        }
        if (t == null) {
            LOG.error("Could not find service: " + clazz.name)
            return null
        }
        return t
    }

    companion object {
        private val LOG = Logger.getInstance(ProjectManager::class.java)
        private val FALLBACK_INSTANCE = ProjectManager()

        @JvmStatic
        fun getInstance(): ProjectManager {
            return FALLBACK_INSTANCE
        }

        @JvmStatic
        fun getInstance(project: Project?): ProjectManager {
            if (project == null || project.isDisposed) {
                return FALLBACK_INSTANCE
            }
            val service: ProjectManager? = project.getService(ProjectManager::class.java)
            return service ?: FALLBACK_INSTANCE
        }
    }
}
