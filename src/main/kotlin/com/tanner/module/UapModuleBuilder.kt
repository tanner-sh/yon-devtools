package com.tanner.module;

import com.intellij.ide.util.projectWizard.ModuleBuilder;
import com.intellij.ide.util.projectWizard.ModuleWizardStep;
import com.intellij.ide.util.projectWizard.WizardContext;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.module.JavaModuleType;
import com.intellij.openapi.module.ModifiableModuleModel;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleType;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.projectRoots.JavaSdk;
import com.intellij.openapi.projectRoots.JavaSdkVersion;
import com.intellij.openapi.projectRoots.Sdk;
import com.intellij.openapi.roots.CompilerModuleExtension;
import com.intellij.openapi.roots.ContentEntry;
import com.intellij.openapi.roots.LanguageLevelProjectExtension;
import com.intellij.openapi.roots.ModifiableRootModel;
import com.intellij.openapi.roots.ProjectRootManager;
import com.intellij.openapi.roots.libraries.Library;
import com.intellij.openapi.roots.ui.configuration.ModulesProvider;
import com.intellij.openapi.util.Pair;
import com.intellij.openapi.util.io.FileUtil;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VfsUtilCore;
import com.intellij.openapi.vfs.VirtualFile;
import com.tanner.base.BusinessException;
import com.tanner.base.ConfigureFileUtil;
import com.tanner.ui.UapIcons;
import com.tanner.ui.UapNotifications;
import com.intellij.openapi.util.text.StringUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.Icon;
import java.io.File;
import java.io.IOException;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.List;

/**
 * ncc 模块创建器 用于将含有src的目录转为依赖nc的可调试java module
 */
public class UapModuleBuilder extends ModuleBuilder {

    private List<Pair<String, String>> mySourcePaths;
    private Library[] libraries;
    private String myCompilerOutputPath;
    private boolean wizardConfigured;
    private String wizardNcModuleCode;
    private boolean wizardBindClasspath = true;

    public void markWizardConfigured(String ncModuleCode, boolean bindClasspath) {
        this.wizardConfigured = true;
        this.wizardNcModuleCode = ncModuleCode;
        this.wizardBindClasspath = bindClasspath;
    }

    @Override
    public @Nullable String getBuilderId() {
        return "yon.uap.module.builder";
    }

    @Override
    public String getPresentableName() {
        return "UAP 模块";
    }

    @Override
    public String getDescription() {
        return "创建面向 UAP、NC6x 与 NCC 开发的业务模块，自动生成 META-INF/module.xml";
    }

    @Override
    public Icon getNodeIcon() {
        return UapIcons.ACTION_LOGO;
    }

    @Override
    public @Nullable ModuleWizardStep getCustomOptionsStep(WizardContext context, Disposable parentDisposable) {
        return new UapModuleWizardStep(this);
    }

    @Override
    public ModuleType<?> getModuleType() {
        return JavaModuleType.getModuleType();
    }

    @Override
    public @Nullable List<Module> commit(@NotNull Project project, ModifiableModuleModel model,
                                         ModulesProvider modulesProvider) {
        LanguageLevelProjectExtension extension = LanguageLevelProjectExtension.getInstance(
                ProjectManager.getInstance().getDefaultProject());
        Boolean aDefault = extension.getDefault();
        LanguageLevelProjectExtension instance = LanguageLevelProjectExtension.getInstance(project);
        if (aDefault != null && !aDefault) {
            instance.setLanguageLevel(extension.getLanguageLevel());
        } else {
            Sdk sdk = ProjectRootManager.getInstance(project).getProjectSdk();
            if (sdk != null) {
                JavaSdkVersion version = JavaSdk.getInstance().getVersion(sdk);
                if (version != null) {
                    instance.setLanguageLevel(version.getMaxLanguageLevel());
                    instance.setDefault(true);
                }
            }
        }
        List<Module> modules = super.commit(project, model, modulesProvider);
        if (wizardConfigured && modules != null && !modules.isEmpty()) {
            initializeWizardModule(project, modules.get(0));
        }
        return modules;
    }

    private void initializeWizardModule(Project project, Module createdModule) {
        String contentEntryPath = getContentEntryPath();
        if (StringUtil.isEmptyOrSpaces(contentEntryPath)) {
            return;
        }
        try {
            String ncCode = StringUtil.isEmptyOrSpaces(wizardNcModuleCode)
                    ? createdModule.getName() : wizardNcModuleCode;
            ConfigureFileUtil util = new ConfigureFileUtil();
            File metaInfDir = new File(contentEntryPath, "META-INF");
            metaInfDir.mkdirs();
            File moduleXml = new File(metaInfDir, "module.xml");
            if (!moduleXml.exists()) {
                String template = util.readTemplate("module.xml");
                util.outFile(moduleXml, MessageFormat.format(template, ncCode), "gb2312", false);
                LocalFileSystem.getInstance().refreshAndFindFileByIoFile(metaInfDir);
            }
            if (wizardBindClasspath) {
                com.tanner.base.ProjectManager.getInstance().setModuleLibrary(project, createdModule);
            }
        } catch (Exception e) {
            UapNotifications.warn(project, "模块初始化提示",
                    "模块已创建，但初始化 UAP 配置或类路径时遇到问题：" + e.getMessage());
        }
    }

    @Override
    public void setupRootModel(@NotNull ModifiableRootModel rootModel) {
        //设置jdk
        CompilerModuleExtension compilerModuleExtension = rootModel.getModuleExtension(
                CompilerModuleExtension.class);
        compilerModuleExtension.setExcludeOutput(true);
        if (this.myJdk != null) {
            rootModel.setSdk(this.myJdk);
        } else {
            rootModel.inheritSdk();
        }
        //设置source目录
        ContentEntry contentEntry = this.doAddContentEntry(rootModel);
        if (contentEntry != null) {
            List<Pair<String, String>> sourcePaths = this.getSourcePaths();
            if (sourcePaths != null) {
                for (Pair<String, String> path : sourcePaths) {
                    String moduleLibraryPath = path.getFirst();
                    VirtualFile sourceRoot = LocalFileSystem.getInstance()
                            .refreshAndFindFileByPath(FileUtil.toSystemIndependentName(moduleLibraryPath));
                    if (sourceRoot != null) {
                        contentEntry.addSourceFolder(sourceRoot, false, path.getSecond());
                    }
                }
            }
        }
        //设置输出目录
        if (this.myCompilerOutputPath != null) {
            String canonicalPath;
            try {
                canonicalPath = FileUtil.resolveShortWindowsName(this.myCompilerOutputPath);
            } catch (IOException var11) {
                canonicalPath = this.myCompilerOutputPath;
            }
            compilerModuleExtension.setCompilerOutputPath(VfsUtilCore.pathToUrl(canonicalPath));
        } else {
            compilerModuleExtension.inheritCompilerOutputPath(true);
        }
        //设置依赖
        if (this.libraries != null) {
            for (Library library : libraries) {
                rootModel.addLibraryEntry(library);
            }
        }
    }

    public List<Pair<String, String>> getSourcePaths() {
        if (this.mySourcePaths == null) {
            List<Pair<String, String>> paths = new ArrayList<>();
            String entryPath = this.getContentEntryPath();
            String path = entryPath + File.separator + "src";
            (new File(path)).mkdirs();
            paths.add(Pair.create(path, ""));
            return paths;
        } else {
            return this.mySourcePaths;
        }
    }

    public void setSourcePaths(List<Pair<String, String>> sourcePaths) {
        this.mySourcePaths = sourcePaths != null ? new ArrayList<>(sourcePaths) : null;
    }

    public void addSourcePath(Pair<String, String> sourcePathInfo) {
        if (this.mySourcePaths == null) {
            this.mySourcePaths = new ArrayList<>();
        }
        this.mySourcePaths.add(sourcePathInfo);
    }

    public void setLibraries(Library[] libraries) {
        this.libraries = libraries;
    }

    public final void setCompilerOutputPath(String compilerOutputPath) {
        this.myCompilerOutputPath = acceptParameter(compilerOutputPath);
    }

}
