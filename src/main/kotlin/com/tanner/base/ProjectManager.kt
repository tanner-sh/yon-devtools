package com.tanner.base;

import com.intellij.openapi.application.Application;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.LibraryOrderEntry;
import com.intellij.openapi.roots.ModuleRootManager;
import com.intellij.openapi.roots.ModuleRootModificationUtil;
import com.intellij.openapi.roots.OrderEntry;
import com.intellij.openapi.roots.libraries.Library;
import com.intellij.openapi.roots.libraries.LibraryTable;
import com.intellij.openapi.roots.libraries.LibraryTablesRegistrar;

import java.util.ArrayList;
import java.util.List;

@Service(Service.Level.PROJECT)
public final class ProjectManager {

    private static final Logger LOG = Logger.getInstance(ProjectManager.class);
    private static final ProjectManager FALLBACK_INSTANCE = new ProjectManager();

    public ProjectManager() {
    }

    public static ProjectManager getInstance() {
        return FALLBACK_INSTANCE;
    }

    public static ProjectManager getInstance(Project project) {
        if (project == null || project.isDisposed()) {
            return FALLBACK_INSTANCE;
        }
        ProjectManager service = project.getService(ProjectManager.class);
        return service != null ? service : FALLBACK_INSTANCE;
    }

    public Module[] getAllModule(Project project) {
        return ModuleManager.getInstance(project).getModules();
    }

    public Module getModule(Project project, String moduleName) {
        return ModuleManager.getInstance(project).findModuleByName(moduleName);
    }

    public Library[] getProjectLibraries(Project project) throws BusinessException {
        List<String> list = ClassPathConstantUtil.getNCLibrary();
        List<Library> libraries = new ArrayList<>();
        LibraryTable libraryTable = getLibraryTable(project);
        for (String libName : list) {
            Library library = libraryTable.getLibraryByName(libName);
            if (library == null) {
                throw new BusinessException(300, "uap libraries缺失！请先到集成配置设置nc类路径\n");
            }
            libraries.add(library);
        }
        return libraries.toArray(new Library[0]);
    }

    private LibraryTable getLibraryTable(Project project) {
        return LibraryTablesRegistrar.getInstance().getLibraryTable(project);
    }

    public void setModuleLibrary(Project project, Module module) throws BusinessException {
        if (project == null || module == null) {
            return;
        }
        Library[] libraries = getProjectLibraries(project);
        if (libraries == null || libraries.length == 0) {
            throw new BusinessException("this project is not set uap libraries!");
        }
        Runnable applyDependencies = () -> {
            if (project.isDisposed() || module.isDisposed()) {
                return;
            }
            for (Library library : libraries) {
                if (!hasLibrary(module, library)) {
                    ModuleRootModificationUtil.addDependency(module, library);
                }
            }
        };
        Application app = ApplicationManager.getApplication();
        if (app == null || app.isDispatchThread()) {
            applyDependencies.run();
        } else {
            app.invokeAndWait(applyDependencies);
        }
    }

    public void setAllModuleLibrary(Project project) throws BusinessException {
        Module[] modules = getAllModule(project);
        Library[] libraries = getProjectLibraries(project);
        Runnable applyDependencies = () -> {
            if (project.isDisposed()) {
                return;
            }
            for (Module module : modules) {
                if (module.isDisposed() || ModuleRootUtil.findPrimaryContentRoot(module) == null) {
                    continue;
                }
                for (Library library : libraries) {
                    if (!hasLibrary(module, library)) {
                        ModuleRootModificationUtil.addDependency(module, library);
                    }
                }
            }
        };
        Application app = ApplicationManager.getApplication();
        if (app == null || app.isDispatchThread()) {
            applyDependencies.run();
        } else {
            app.invokeAndWait(applyDependencies);
        }
    }

    private boolean hasLibrary(Module module, Library library) {
        for (OrderEntry entry : ModuleRootManager.getInstance(module).getOrderEntries()) {
            if (entry instanceof LibraryOrderEntry libraryEntry
                    && library.equals(libraryEntry.getLibrary())) {
                return true;
            }
        }
        return false;
    }

    public <T> T getService(Project project, Class<T> clazz) {
        T t;
        try {
            t = project.getService(clazz);
        } catch (Throwable e) {
            return null;
        }
        if (t == null) {
            LOG.error("Could not find service: " + clazz.getName());
            return null;
        }
        return t;
    }

}
