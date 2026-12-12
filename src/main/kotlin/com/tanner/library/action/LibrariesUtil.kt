package com.tanner.library.action

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.OrderRootType
import com.intellij.openapi.roots.libraries.Library
import com.intellij.openapi.roots.libraries.LibraryTablesRegistrar
import com.intellij.openapi.util.Computable
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFileManager
import com.tanner.base.BusinessException
import com.tanner.base.ClassPathConstantUtil
import com.tanner.base.ProjectManager
import com.tanner.base.UapHomeProfileDetector
import com.tanner.base.UapProjectEnvironment
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java.util.jar.JarFile

object LibrariesUtil {

    private val LOG = Logger.getInstance(LibrariesUtil::class.java)
    const val CONFLICT_BACKUP_DIR_NAME: String = ".conflict-backup"

    data class ConflictRecord(
        val kind: String,
        val serverName: String,
        val relativePath: String,
        val activeTarget: Path,
        val backupPath: Path
    )

    data class LibraryRootEntry(
        val url: String,
        val isJarDirectory: Boolean,
        val isRecursive: Boolean = false
    )

    data class LibraryRootsSnapshot(
        val libraryRoots: Map<String, Pair<List<LibraryRootEntry>, List<LibraryRootEntry>>>,
        val existingNames: Set<String>
    )

    private fun isJarDirectoryRecursive(lib: Library, dirUrl: String, rootType: OrderRootType): Boolean {
        if (!lib.isJarDirectory(dirUrl, rootType)) return false
        val dirVf = VirtualFileManager.getInstance().findFileByUrl(dirUrl) ?: return false
        for (file in lib.getFiles(rootType)) {
            val localFile = VfsUtilCore.getVirtualFileForJar(file) ?: file
            if (localFile != dirVf && VfsUtilCore.isAncestor(dirVf, localFile, true) && localFile.parent != dirVf) {
                return true
            }
        }
        return false
    }

    /**
     * Captures the current project-level UAP library roots (including jar-directory and recursion flags)
     * so a failed or cancelled Home switch can restore every NC library back to the previously active Home.
     */
    @JvmStatic
    fun snapshotProjectLibraries(project: Project?): LibraryRootsSnapshot? {
        if (project == null || project.isDisposed) return null
        val ncNames = ClassPathConstantUtil.getNCLibrary()
        return ApplicationManager.getApplication().runReadAction(Computable {
            if (project.isDisposed) return@Computable null
            val table = LibraryTablesRegistrar.getInstance().getLibraryTable(project)
            val roots = LinkedHashMap<String, Pair<List<LibraryRootEntry>, List<LibraryRootEntry>>>(ncNames.size)
            val existing = LinkedHashSet<String>()
            for (name in ncNames) {
                val lib = table.getLibraryByName(name)
                if (lib != null) {
                    existing.add(name)
                    val classEntries = lib.getUrls(OrderRootType.CLASSES).map { url ->
                        val isJarDir = lib.isJarDirectory(url, OrderRootType.CLASSES)
                        LibraryRootEntry(
                            url = url,
                            isJarDirectory = isJarDir,
                            isRecursive = isJarDir && isJarDirectoryRecursive(lib, url, OrderRootType.CLASSES)
                        )
                    }
                    val sourceEntries = lib.getUrls(OrderRootType.SOURCES).map { url ->
                        val isJarDir = lib.isJarDirectory(url, OrderRootType.SOURCES)
                        LibraryRootEntry(
                            url = url,
                            isJarDirectory = isJarDir,
                            isRecursive = isJarDir && isJarDirectoryRecursive(lib, url, OrderRootType.SOURCES)
                        )
                    }
                    roots[name] = classEntries to sourceEntries
                }
            }
            LibraryRootsSnapshot(libraryRoots = roots, existingNames = existing)
        })
    }

    /**
     * Restores project-level UAP library roots captured by [snapshotProjectLibraries],
     * preserving jar-directory flags and recursion for both classes and sources.
     */
    @JvmStatic
    fun restoreProjectLibraries(project: Project?, snapshot: LibraryRootsSnapshot?) {
        if (project == null || project.isDisposed || snapshot == null) return
        val ncNames = ClassPathConstantUtil.getNCLibrary()
        val restoreTask = Runnable {
            if (project.isDisposed) return@Runnable
            val tableModel = LibraryTablesRegistrar.getInstance().getLibraryTable(project).modifiableModel
            val librariesToUpdate = LinkedHashMap<String, Library>()
            for (name in ncNames) {
                val existing = tableModel.getLibraryByName(name)
                if (name in snapshot.existingNames) {
                    val lib = existing ?: tableModel.createLibrary(name)
                    librariesToUpdate[name] = lib
                } else if (existing != null) {
                    tableModel.removeLibrary(existing)
                }
            }
            for ((name, lib) in librariesToUpdate) {
                val (classEntries, sourceEntries) = snapshot.libraryRoots[name]
                    ?: (emptyList<LibraryRootEntry>() to emptyList())
                val libModel = lib.modifiableModel
                for (url in libModel.getUrls(OrderRootType.CLASSES)) {
                    libModel.removeRoot(url, OrderRootType.CLASSES)
                }
                for (url in libModel.getUrls(OrderRootType.SOURCES)) {
                    libModel.removeRoot(url, OrderRootType.SOURCES)
                }
                for (entry in classEntries) {
                    if (entry.isJarDirectory) {
                        libModel.addJarDirectory(entry.url, entry.isRecursive, OrderRootType.CLASSES)
                    } else {
                        libModel.addRoot(entry.url, OrderRootType.CLASSES)
                    }
                }
                for (entry in sourceEntries) {
                    if (entry.isJarDirectory) {
                        libModel.addJarDirectory(entry.url, entry.isRecursive, OrderRootType.SOURCES)
                    } else {
                        libModel.addRoot(entry.url, OrderRootType.SOURCES)
                    }
                }
                WriteCommandAction.runWriteCommandAction(project, Runnable { libModel.commit() })
            }
            WriteCommandAction.runWriteCommandAction(project, Runnable { tableModel.commit() })
            runCatching { ProjectManager.getInstance().setAllModuleLibrary(project) }
        }
        if (ApplicationManager.getApplication().isDispatchThread) {
            restoreTask.run()
        } else {
            ApplicationManager.getApplication().invokeAndWait(restoreTask)
        }
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun setLibraries(project: Project?, homePath: String?) {
        val env = UapProjectEnvironment.getInstance(project)
        setLibraries(
            project = project,
            homePath = homePath,
            zeroMutationMode = env?.zeroMutationMode ?: true,
            activeWebApp = env?.activeWebApp
        )
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun setLibraries(
        project: Project?,
        homePath: String?,
        zeroMutationMode: Boolean,
        activeWebApp: String?
    ) {
        //nc类路径
        val ncLibraries = ClassPathConstantUtil.getNCLibrary()
        //判断nchome是否存在
        if (homePath == null || StringUtil.isEmptyOrSpaces(homePath)) {
            throw BusinessException("请先设置home路径")
        }
        val homeFile = File(homePath)
        if (!homeFile.exists()) {
            throw BusinessException("home不存在，请检查")
        }
        ProgressManager.checkCanceled()
        val libraryPaths = if (zeroMutationMode) {
            computeZeroMutationLibraryPaths(homeFile.toPath(), activeWebApp)
        } else {
            computeLegacyMigratingLibraryPaths(project, homePath)
        }
        ProgressManager.checkCanceled()
        applyLibraries(project, ncLibraries, libraryPaths)
        recordSuccessfulLibrarySync(project, homeFile.toPath(), zeroMutationMode, activeWebApp)
    }

    private fun recordSuccessfulLibrarySync(
        project: Project?,
        homeDir: Path,
        zeroMutationMode: Boolean,
        activeWebApp: String?
    ) {
        val env = UapProjectEnvironment.getInstance(project) ?: return
        val normHome = homeDir.toAbsolutePath().normalize()
        val profile = UapHomeProfileDetector.detect(normHome)
        val resolvedApp = profile.resolveActiveWebAppName(activeWebApp)
        env.lastSyncedHomePath = normHome.toString()
        env.lastSyncedWebApp = resolvedApp
        env.lastSyncedZeroMutationMode = zeroMutationMode.toString()
    }

    /**
     * Strictly read-only classpath assembly: never moves, deletes, or extracts any file in NC Home.
     * Supports classic Tomcat 7/8.5/9 Homes (both unmigrated and migrated) and FBIP 8.2 Spring Boot Homes.
     */
    @JvmStatic
    fun computeZeroMutationLibraryPaths(
        homeDir: Path,
        activeWebApp: String? = null
    ): Map<String, List<String>> {
        val normHome = homeDir.toAbsolutePath().normalize()
        val profile = UapHomeProfileDetector.detect(normHome)
        val libraryPaths = LinkedHashMap<String, List<String>>()

        if (profile.isSpringBootLayout()) {
            val appRoot = profile.effectiveAppRoot
            val nccloudRoots = ArrayList<String>(2)
            val webInfClasses = appRoot.resolve("WEB-INF").resolve("classes")
            if (Files.isDirectory(webInfClasses)) {
                nccloudRoots.add(webInfClasses.toString())
            }
            val webInfLib = appRoot.resolve("WEB-INF").resolve("lib")
            if (Files.isDirectory(webInfLib)) {
                nccloudRoots.add(webInfLib.toString())
            }
            val resourcesDir = appRoot.resolve("resources")
            val resourcesList = if (Files.isDirectory(resourcesDir)) listOf(resourcesDir.toString()) else emptyList()
            val moduleMap = scanModules(appRoot.resolve("modules").toString())

            libraryPaths[ClassPathConstantUtil.PATH_NAME_ANT] = emptyList()
            libraryPaths[ClassPathConstantUtil.PATH_NAME_NCCLOUD] = nccloudRoots
            libraryPaths[ClassPathConstantUtil.PATH_NAME_PRODUCT] = emptyList()
            libraryPaths[ClassPathConstantUtil.PATH_NAME_MIDDLEWARE] = emptyList()
            libraryPaths[ClassPathConstantUtil.PATH_NAME_FRAMEWORK] = emptyList()
            libraryPaths[ClassPathConstantUtil.PATH_NAME_PUBLIC] =
                moduleMap[ClassPathConstantUtil.PATH_NAME_PUBLIC].orEmpty()
            libraryPaths[ClassPathConstantUtil.PATH_NAME_CLIENT] =
                moduleMap[ClassPathConstantUtil.PATH_NAME_CLIENT].orEmpty()
            libraryPaths[ClassPathConstantUtil.PATH_NAME_PRIVATE] =
                moduleMap[ClassPathConstantUtil.PATH_NAME_PRIVATE].orEmpty()
            libraryPaths[ClassPathConstantUtil.PATH_NAME_LANG] =
                scanJarAndClasses(appRoot.resolve("langlib").toString(), false, false)
            libraryPaths[ClassPathConstantUtil.PATH_NAME_EJB] = emptyList()
            libraryPaths[ClassPathConstantUtil.PATH_NAME_RESOURCES] = resourcesList
            return libraryPaths
        }

        val homePath = normHome.toString()
        val antUrl = scanJarAndClasses(homePath + File.separator + "ant", true, false)
        val frameworkList = scanJarAndClasses(homePath + File.separator + "framework", false, false)
        val middlewareList = scanJarAndClasses(homePath + File.separator + "middleware", false, true)
        val langList = scanJarAndClasses(homePath + File.separator + "langlib", false, false)
        val ejbList = scanJarAndClasses(homePath + File.separator + "ejb", false, false)
        val resourcePath = homePath + File.separator + "resources"
        val resourcesList = if (File(resourcePath).exists()) listOf(resourcePath) else emptyList()
        val moduleMap = scanModules(homePath + File.separator + "modules")

        val externalClassesDir = normHome.resolve("external").resolve("classes")
        val externalLibDir = normHome.resolve("external").resolve("lib")
        val baseLibDir = normHome.resolve("lib")

        val activeAppInfo = profile.resolveActiveWebApp(activeWebApp)
        val nccloudRoots = ArrayList<String>(3)
        var externalClassesPlacedInNccloud = false
        if (activeAppInfo != null) {
            val webInfClasses = activeAppInfo.webInfDir.resolve("classes")
            val webInfLib = activeAppInfo.webInfDir.resolve("lib")
            val hasWebInfClasses = Files.isDirectory(webInfClasses)
            val hasWebInfLib = Files.isDirectory(webInfLib)
            if (hasWebInfClasses) {
                nccloudRoots.add(webInfClasses.toString())
            }
            if (hasWebInfLib && Files.isDirectory(externalClassesDir)) {
                // Keep external/classes hotfix overrides (e.g. fbip_v81 ResourceInitor.class) ahead of WEB-INF/lib JARs.
                nccloudRoots.add(externalClassesDir.toString())
                externalClassesPlacedInNccloud = true
            }
            if (hasWebInfLib) {
                nccloudRoots.add(webInfLib.toString())
            }
        }

        val productList = ArrayList<String>(3)
        if (!externalClassesPlacedInNccloud && Files.isDirectory(externalClassesDir)) {
            productList.add(externalClassesDir.toString())
        }
        if (Files.isDirectory(externalLibDir)) {
            productList.add(externalLibDir.toString())
        }
        if (Files.isDirectory(baseLibDir)) {
            productList.add(baseLibDir.toString())
        }

        libraryPaths[ClassPathConstantUtil.PATH_NAME_ANT] = antUrl
        libraryPaths[ClassPathConstantUtil.PATH_NAME_NCCLOUD] = nccloudRoots
        libraryPaths[ClassPathConstantUtil.PATH_NAME_PRODUCT] = productList
        libraryPaths[ClassPathConstantUtil.PATH_NAME_MIDDLEWARE] = middlewareList
        libraryPaths[ClassPathConstantUtil.PATH_NAME_FRAMEWORK] = frameworkList
        libraryPaths[ClassPathConstantUtil.PATH_NAME_PUBLIC] =
            moduleMap[ClassPathConstantUtil.PATH_NAME_PUBLIC].orEmpty()
        libraryPaths[ClassPathConstantUtil.PATH_NAME_CLIENT] =
            moduleMap[ClassPathConstantUtil.PATH_NAME_CLIENT].orEmpty()
        libraryPaths[ClassPathConstantUtil.PATH_NAME_PRIVATE] =
            moduleMap[ClassPathConstantUtil.PATH_NAME_PRIVATE].orEmpty()
        libraryPaths[ClassPathConstantUtil.PATH_NAME_LANG] = langList
        libraryPaths[ClassPathConstantUtil.PATH_NAME_EJB] = ejbList
        libraryPaths[ClassPathConstantUtil.PATH_NAME_RESOURCES] = resourcesList
        return libraryPaths
    }

    @Throws(BusinessException::class)
    private fun computeLegacyMigratingLibraryPaths(project: Project?, homePath: String): Map<String, List<String>> {
        /*扫描 nc home */
        //设置ant
        val antPath = homePath + File.separator + "ant"
        val antUrl = scanJarAndClasses(antPath, true, false)
        //设置framework
        val frameworkPath = homePath + File.separator + "framework"
        val frameworkList = scanJarAndClasses(frameworkPath, false, false)
        //设置middleware
        val middlewarePath = homePath + File.separator + "middleware"
        val middlewareList = scanJarAndClasses(middlewarePath, false, true)
        //扫描lang目录
        val langPath = homePath + File.separator + "langlib"
        val langList = scanJarAndClasses(langPath, false, false)
        //扫描hotwebs
        val externalPath = homePath + File.separator + "external"
        hotwebEspecial(project, homePath, externalPath, "nccloud", "ncchr", "fbip")//移动pub_platform到external
        //扫描lib 和 external
        val libPath = homePath + File.separator + "lib"
        val libList = scanJarAndClasses(libPath, false, false)
        val externalList = scanJarAndClasses(externalPath, true, true)
        val productList = ArrayList<String>()
        productList.addAll(libList)
        productList.addAll(externalList)
        //扫描ejb目录
        val ejbPath = homePath + File.separator + "ejb"
        val ejbList = scanJarAndClasses(ejbPath, false, false)
        //扫描resource
        val resourcePath = homePath + File.separator + "resources"
        val resourcesList = ArrayList<String>()
        resourcesList.add(resourcePath)
        //扫描modules
        val modulesPath = homePath + File.separator + "modules"
        val moduleMap = scanModules(modulesPath)
        val libraryPaths = HashMap<String, List<String>>(moduleMap)
        libraryPaths[ClassPathConstantUtil.PATH_NAME_ANT] = antUrl
        libraryPaths[ClassPathConstantUtil.PATH_NAME_NCCLOUD] = emptyList()
        libraryPaths[ClassPathConstantUtil.PATH_NAME_FRAMEWORK] = frameworkList
        libraryPaths[ClassPathConstantUtil.PATH_NAME_MIDDLEWARE] = middlewareList
        libraryPaths[ClassPathConstantUtil.PATH_NAME_LANG] = langList
        libraryPaths[ClassPathConstantUtil.PATH_NAME_PRODUCT] = productList
        libraryPaths[ClassPathConstantUtil.PATH_NAME_EJB] = ejbList
        libraryPaths[ClassPathConstantUtil.PATH_NAME_RESOURCES] = resourcesList
        return libraryPaths
    }

    /**
     * Collects all local filesystem root paths currently registered across the project's UAP libraries.
     * Used by pre-launch consistency checks to detect cross-Home mismatches before starting a debug server.
     */
    @JvmStatic
    fun collectProjectUapLibraryRootPaths(project: Project?): List<Path> {
        if (project == null || project.isDisposed) return emptyList()
        val ncNames = ClassPathConstantUtil.getNCLibrary()
        return ApplicationManager.getApplication().runReadAction(Computable {
            if (project.isDisposed) return@Computable emptyList()
            val table = LibraryTablesRegistrar.getInstance().getLibraryTable(project)
            val roots = ArrayList<Path>()
            for (name in ncNames) {
                val lib = table.getLibraryByName(name) ?: continue
                for (url in lib.getUrls(OrderRootType.CLASSES)) {
                    val localPath = VirtualFileManager.extractPath(url).substringBefore("!/")
                    if (localPath.isNotBlank()) {
                        runCatching { Path.of(localPath).toAbsolutePath().normalize() }
                            .getOrNull()
                            ?.let { roots.add(it) }
                    }
                }
            }
            roots
        })
    }

    @JvmStatic
    fun collectProjectUapLibraryRootsByName(project: Project?): Map<String, List<Path>> {
        if (project == null || project.isDisposed) return emptyMap()
        val ncNames = ClassPathConstantUtil.getNCLibrary()
        return ApplicationManager.getApplication().runReadAction(Computable {
            if (project.isDisposed) return@Computable emptyMap()
            val table = LibraryTablesRegistrar.getInstance().getLibraryTable(project)
            val result = LinkedHashMap<String, List<Path>>()
            for (name in ncNames) {
                val lib = table.getLibraryByName(name) ?: continue
                val roots = ArrayList<Path>()
                for (url in lib.getUrls(OrderRootType.CLASSES)) {
                    val localPath = VirtualFileManager.extractPath(url).substringBefore("!/")
                    if (localPath.isNotBlank()) {
                        runCatching { Path.of(localPath).toAbsolutePath().normalize() }
                            .getOrNull()
                            ?.let { roots.add(it) }
                    }
                }
                result[name] = roots
            }
            result
        })
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun setLibrariesWithProgress(project: Project?, homePath: String?) {
        val env = UapProjectEnvironment.getInstance(project)
        setLibrariesWithProgress(
            project = project,
            homePath = homePath,
            zeroMutationMode = env?.zeroMutationMode ?: true,
            activeWebApp = env?.activeWebApp
        )
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun setLibrariesWithProgress(
        project: Project?,
        homePath: String?,
        zeroMutationMode: Boolean,
        activeWebApp: String?
    ) {
        val failure = AtomicReference<BusinessException>()
        val completed = ProgressManager.getInstance().runProcessWithProgressSynchronously(
            Runnable {
                try {
                    setLibraries(project, homePath, zeroMutationMode, activeWebApp)
                } catch (exception: BusinessException) {
                    failure.set(exception)
                }
            }, "正在配置 UAP 类路径…", true, project
        )
        if (!completed) {
            throw BusinessException("设置 UAP 类库已取消")
        }
        failure.get()?.let { throw it }
    }

    @Throws(BusinessException::class)
    private fun applyLibraries(
        project: Project?, libraryNames: List<String>,
        libraryPaths: Map<String, List<String>>
    ) {
        val failure = AtomicReference<BusinessException>()
        val applyTask = Runnable {
            try {
                val model = LibraryTablesRegistrar.getInstance()
                    .getLibraryTable(checkNotNull(project)).modifiableModel
                val libraryMap = HashMap<String, Library>()
                for (libraryName in libraryNames) {
                    val library = model.getLibraryByName(libraryName) ?: model.createLibrary(libraryName)
                    libraryMap[libraryName] = library
                }
                for ((key, value) in libraryPaths) {
                    val library = libraryMap[key]
                    if (library != null) {
                        setLibrary(value, project, library.modifiableModel)
                    }
                }
                WriteCommandAction.runWriteCommandAction(project, Runnable { model.commit() })
                ProjectManager.getInstance().setAllModuleLibrary(project)
            } catch (exception: BusinessException) {
                failure.set(exception)
            }
        }
        if (ApplicationManager.getApplication().isDispatchThread) {
            applyTask.run()
        } else {
            ApplicationManager.getApplication().invokeAndWait(applyTask)
        }
        failure.get()?.let { throw it }
    }

    /**
     * 设置依赖库
     *
     * @param urlSet       urlSet
     * @param project      project
     * @param libraryModel libraryModel
     */
    private fun setLibrary(
        urlSet: List<String>, project: Project?,
        libraryModel: Library.ModifiableModel
    ) {
        //删除旧的库依赖
        val classUrl = libraryModel.getUrls(OrderRootType.CLASSES)
        val sourceUrl = libraryModel.getUrls(OrderRootType.SOURCES)
        for (url in classUrl) {
            libraryModel.removeRoot(url, OrderRootType.CLASSES)
        }
        for (url in sourceUrl) {
            libraryModel.removeRoot(url, OrderRootType.SOURCES)
        }
        //添加库依赖
        for (url in urlSet) {
            ProgressManager.checkCanceled()
            val file = File(url)
            if (file.exists()) {
                if (!file.name.endsWith("classes") && !file.name
                        .endsWith("resources")
                ) {//非补丁目录,非resources目录
                    libraryModel.addJarDirectory(VirtualFileManager.constructUrl("file", url), false)
                    libraryModel.addJarDirectory(
                        VirtualFileManager.constructUrl("file", url), false,
                        OrderRootType.SOURCES
                    )
                } else {
                    libraryModel.addRoot(VirtualFileManager.constructUrl("file", url), OrderRootType.CLASSES)
                    libraryModel.addRoot(VirtualFileManager.constructUrl("file", url), OrderRootType.SOURCES)
                }
            }
        }
        // 提交库变更
        WriteCommandAction.runWriteCommandAction(project, Runnable { libraryModel.commit() })
    }


    /**
     * 扫描指定目录下的lib 和classes
     *
     * @param basePath basePath
     * @param libFlag  libFlag
     * @return List<String>
     */
    private fun scanJarAndClasses(
        basePath: String, libFlag: Boolean,
        classFlag: Boolean
    ): List<String> {
        val pathList = ArrayList<String>()
        val base = basePath + File.separator
        if (classFlag) {
            //扫描classes
            val classesPath = base + "classes"
            val classesFile = File(classesPath)
            if (classesFile.exists()) {
                pathList.add(classesPath)
            }
        }
        //扫描lib
        var jarPath = base
        if (libFlag) {
            jarPath += "lib"
        }
        val jarFile = File(jarPath)
        if (jarFile.exists()) {
            pathList.add(jarPath)
        }
        //这里暂时不清楚有多少个extra。目前仅仅知道在basepp/MATA-INF下有，因此暂时默认所有的private代码可能会有extra
        var extraPath = base
        if (base.contains("META-INF")) {
            extraPath += "extra"
            val extraFile = File(base)
            if (extraFile.exists()) {
                pathList.add(extraPath)
            }
        }
        return pathList
    }

    /**
     * hotweb下非ui类jar包转移到external下
     *
     * @param homePath     homePath
     * @param externalPath externalPath
     * @param webServers   webServers
     */
    private fun hotwebEspecial(
        project: Project?, homePath: String, externalPath: String,
        vararg webServers: String
    ) {
        migrateHotwebsSafely(
            homeDir = Path.of(homePath),
            externalDir = Path.of(externalPath),
            webServers = webServers.toList(),
            onJarList = { server, jarList ->
                when (server) {
                    "nccloud" -> UapProjectEnvironment.getInstance(project)?.nccloudJar = jarList
                    "ncchr" -> UapProjectEnvironment.getInstance(project)?.ncchrJAR = jarList
                }
            }
        )
    }

    /**
     * Pre-scans and migrates `hotwebs/<server>/WEB-INF/{lib,classes}` into `external/{lib,classes}` (plus `extend`
     * extraction for `nccloud`/`fbip`) without silent data loss:
     * - Same-path byte-identical files are deduplicated cleanly.
     * - Same-path differing files (JARs, loose classes, or `extend` resources) have the displaced version backed up
     *   outside classpath / extend scan roots and recorded in `external/.conflict-backup/conflict-manifest.log`.
     * - Source files are deleted ONLY after the target copy is verified byte-identical on disk.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(BusinessException::class)
    fun migrateHotwebsSafely(
        homeDir: Path,
        externalDir: Path,
        webServers: List<String> = listOf("nccloud", "ncchr", "fbip"),
        onJarList: ((String, String) -> Unit)? = null
    ): List<ConflictRecord> {
        val normHome = homeDir.toAbsolutePath().normalize()
        val normExternal = externalDir.toAbsolutePath().normalize()
        val hotwebsRoot = normHome.resolve("hotwebs")
        val externalLibDir = normExternal.resolve("lib")
        val externalClassesDir = normExternal.resolve("classes")
        val externalConflictBackupRoot = normExternal.resolve(CONFLICT_BACKUP_DIR_NAME)
        val conflicts = ArrayList<ConflictRecord>()
        val failures = ArrayList<String>()

        for (server in webServers) {
            ProgressManager.checkCanceled()
            val webInfDir = hotwebsRoot.resolve(server).resolve("WEB-INF")
            val hotwebLibDir = webInfDir.resolve("lib")
            val fromClasses = webInfDir.resolve("classes")

            // 1. 独立处理 WEB-INF/lib（不再因缺少 lib 目录而跳过同级 WEB-INF/classes！）
            if (Files.isDirectory(hotwebLibDir, LinkOption.NOFOLLOW_LINKS)) {
                val files = hotwebLibDir.toFile().listFiles()
                val regularLibFiles = files?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()
                if (regularLibFiles.isNotEmpty()) {
                    if (Files.exists(externalLibDir, LinkOption.NOFOLLOW_LINKS) &&
                        !Files.isDirectory(externalLibDir, LinkOption.NOFOLLOW_LINKS)
                    ) {
                        val msg = "external/lib 目标路径不是目录: $externalLibDir"
                        LOG.warn("转移 hotwebs/$server/WEB-INF/lib 失败: $msg")
                        failures.add("hotwebs/$server/WEB-INF/lib -> $externalLibDir: $msg")
                    } else if (Files.isDirectory(externalLibDir, LinkOption.NOFOLLOW_LINKS)) {
                        val isNCCloudFlag = server == "nccloud" || server == "fbip"
                        val jarBuffer = StringBuilder()
                        for (file in regularLibFiles) {
                            ProgressManager.checkCanceled()
                            try {
                                if (file.name.endsWith("jar") && !file.name.contains("_src")) {
                                    jarBuffer.append(",").append(file.name)
                                    if (isNCCloudFlag) {
                                        conflicts.addAll(
                                            extractConfigResourcesSafely(
                                                homeDir = normHome,
                                                server = server,
                                                jarFile = file,
                                                conflictBackupRoot = externalConflictBackupRoot
                                            )
                                        )
                                    }
                                }
                                moveHotwebArtifactSafelyWithRecord(
                                    sourceFile = file.toPath(),
                                    externalLibDir = externalLibDir,
                                    serverName = server
                                )?.let { conflicts.add(it) }
                            } catch (e: IOException) {
                                val detail = "hotwebs/$server/WEB-INF/lib/${file.name} -> $externalLibDir: ${e.message}"
                                LOG.warn("转移 $detail", e)
                                failures.add(detail)
                            }
                        }
                        val rawJars = jarBuffer.toString()
                        if (rawJars.startsWith(",")) {
                            onJarList?.invoke(server, rawJars.substring(1))
                        }
                    }
                }
            }

            // 2. 独立处理 WEB-INF/classes（即使缺少 WEB-INF/lib 也正常迁移，且路径阻塞/复制失败向上报告！）
            if (Files.isDirectory(fromClasses, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    conflicts.addAll(
                        moveHotwebClassesSafely(
                            sourceClassesDir = fromClasses,
                            externalClassesDir = externalClassesDir,
                            serverName = server,
                            conflictBackupRoot = externalConflictBackupRoot
                        )
                    )
                } catch (e: IOException) {
                    val detail = "hotwebs/$server/WEB-INF/classes -> $externalClassesDir: ${e.message}"
                    LOG.warn("转移 $detail", e)
                    failures.add(detail)
                }
            }
        }

        if (conflicts.isNotEmpty()) {
            appendConflictManifest(externalConflictBackupRoot, conflicts)
        }
        if (failures.isNotEmpty()) {
            throw BusinessException(
                "UAP hotwebs 迁移未完成，已中止类路径同步（共 ${failures.size} 项失败）：\n" +
                    failures.joinToString("\n")
            )
        }
        return conflicts
    }

    /**
     * Moves loose files from `hotwebs/<server>/WEB-INF/classes/` into `external/classes/` without silent overwrite:
     * - Byte-identical files are deduplicated cleanly.
     * - Same-relative-path files with DIFFERENT bytes preserve the displaced file under
     *   `<conflictBackupRoot>/classes/<timestamp>-<serverName>/<relPath>` (outside `external/classes/` so it is
     *   never loaded onto the classpath) before atomically replacing the active target.
     * - Deletes each source file ONLY after verifying the destination bytes match.
     * - Prunes only empty subdirectories under [sourceClassesDir] after migration.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(IOException::class)
    fun moveHotwebClassesSafely(
        sourceClassesDir: Path,
        externalClassesDir: Path,
        serverName: String = "hotweb",
        conflictBackupRoot: Path? = null
    ): List<ConflictRecord> {
        val normSource = sourceClassesDir.toAbsolutePath().normalize()
        val normTarget = externalClassesDir.toAbsolutePath().normalize()
        if (!Files.isDirectory(normSource, LinkOption.NOFOLLOW_LINKS)) {
            return emptyList()
        }
        if (Files.exists(normTarget, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isDirectory(normTarget, LinkOption.NOFOLLOW_LINKS)
        ) {
            throw IOException("目标 classes 路径不是目录（已被文件占用）: $normTarget")
        }
        Files.createDirectories(normTarget)
        val backupRoot = (conflictBackupRoot
            ?: normTarget.parent?.resolve(CONFLICT_BACKUP_DIR_NAME)
            ?: normTarget.resolveSibling(CONFLICT_BACKUP_DIR_NAME))
            .toAbsolutePath().normalize()

        val sourceFiles = ArrayList<Path>()
        val sourceDirs = ArrayList<Path>()
        Files.walkFileTree(normSource, emptySet(), Int.MAX_VALUE, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                ProgressManager.checkCanceled()
                if (Files.isSymbolicLink(dir)) {
                    throw IOException("hotwebs/$serverName/WEB-INF/classes 包含符号链接目录，已中止迁移: $dir")
                }
                if (dir != normSource) {
                    sourceDirs.add(dir)
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                ProgressManager.checkCanceled()
                if (Files.isSymbolicLink(file)) {
                    throw IOException("hotwebs/$serverName/WEB-INF/classes 包含符号链接文件，已中止迁移: $file")
                }
                if (attrs.isRegularFile) {
                    sourceFiles.add(file)
                }
                return FileVisitResult.CONTINUE
            }
        })

        // Pre-validate every destination ancestor and target type BEFORE mutating files
        for (srcFile in sourceFiles) {
            val rel = normSource.relativize(srcFile)
            val targetFile = normTarget.resolve(rel).normalize()
            if (!targetFile.startsWith(normTarget)) {
                throw IOException("非法的 classes 相对路径: $rel")
            }
            var ancestor = targetFile.parent
            while (ancestor != null && ancestor != normTarget) {
                if (Files.exists(ancestor, LinkOption.NOFOLLOW_LINKS) &&
                    !Files.isDirectory(ancestor, LinkOption.NOFOLLOW_LINKS)
                ) {
                    throw IOException("目标父路径已被非目录文件占用，无法迁入 $rel: $ancestor")
                }
                ancestor = ancestor.parent
            }
            if (Files.isDirectory(targetFile, LinkOption.NOFOLLOW_LINKS)) {
                throw IOException("目标文件路径已被目录占用，无法迁入 $rel: $targetFile")
            }
        }

        val conflicts = ArrayList<ConflictRecord>()
        val batchTs = System.currentTimeMillis()
        for (srcFile in sourceFiles.sorted()) {
            ProgressManager.checkCanceled()
            val rel = normSource.relativize(srcFile)
            val relText = rel.toString().replace('\\', '/')
            val targetFile = normTarget.resolve(rel).normalize()
            if (!targetFile.startsWith(normTarget)) {
                throw IOException("非法的 classes 相对路径: $relText")
            }
            targetFile.parent?.let { Files.createDirectories(it) }

            if (Files.isRegularFile(targetFile, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.mismatch(srcFile, targetFile) == -1L) {
                    Files.deleteIfExists(srcFile)
                    continue
                }
                val backupFile = backupRoot
                    .resolve("classes")
                    .resolve("${batchTs}-${sanitizePathToken(serverName)}")
                    .resolve(rel)
                    .normalize()
                if (!backupFile.startsWith(backupRoot)) {
                    throw IOException("非法的 classes 备份路径: $relText")
                }
                backupDisplacedFileAtomically(targetFile, backupFile)
                conflicts.add(
                    ConflictRecord(
                        kind = "classes",
                        serverName = serverName,
                        relativePath = relText,
                        activeTarget = targetFile,
                        backupPath = backupFile
                    )
                )
                LOG.warn("检测到同名但内容不同的 class/资源 [$relText]（处理 $serverName 时），已将原文件备份至: $backupFile")
            }

            val tmpTarget = targetFile.parent.resolve(".${targetFile.fileName}.${UUID.randomUUID().toString().take(8)}.tmp")
            try {
                Files.copy(srcFile, tmpTarget, LinkOption.NOFOLLOW_LINKS, StandardCopyOption.REPLACE_EXISTING)
                Files.move(tmpTarget, targetFile, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(tmpTarget)
            }
            if (Files.isRegularFile(targetFile, LinkOption.NOFOLLOW_LINKS) && Files.mismatch(srcFile, targetFile) == -1L) {
                Files.deleteIfExists(srcFile)
            } else {
                throw IOException("校验迁移后的目标文件失败，已保留源文件: $srcFile")
            }
        }

        // Remove only empty directories inside sourceClassesDir (deepest first), preserving any untouched files
        for (dir in sourceDirs.sortedByDescending { it.nameCount }) {
            if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                val isEmpty = Files.list(dir).use { !it.findAny().isPresent }
                if (isEmpty) {
                    Files.deleteIfExists(dir)
                }
            }
        }
        return conflicts
    }

    /**
     * 读取 jar 包并安全提取 yyconfig 配置资源到 `hotwebs/<server>/WEB-INF/extend`，
     * 若目标已存在且字节不同，先备份旧文件到类路径与 extend 扫描目录之外再原子替换。
     */
    @Throws(IOException::class)
    private fun extractConfigResourcesSafely(
        homeDir: Path,
        server: String,
        jarFile: File,
        conflictBackupRoot: Path
    ): List<ConflictRecord> {
        val outputRoot = homeDir.resolve("hotwebs").resolve(server).resolve("WEB-INF").resolve("extend")
            .toAbsolutePath().normalize()
        val conflicts = ArrayList<ConflictRecord>()
        val batchTs = System.currentTimeMillis()
        JarFile(jarFile.path).use { jar ->
            val entries = jar.entries()
            while (entries.hasMoreElements()) {
                ProgressManager.checkCanceled()
                val entry = entries.nextElement()
                if (entry.isDirectory) {
                    continue
                }
                val name = entry.name
                if (isConfigResource(name)) {
                    val targetPath = resolveExtractionTarget(outputRoot, name)
                    val parentDir = targetPath.parent ?: throw IOException("无法创建解压目录: $targetPath")
                    Files.createDirectories(parentDir)
                    val tmpFile = parentDir.resolve(".${targetPath.fileName}.${UUID.randomUUID().toString().take(8)}.tmp")
                    try {
                        jar.getInputStream(entry).use { inputStream ->
                            BufferedInputStream(inputStream).use { input ->
                                BufferedOutputStream(FileOutputStream(tmpFile.toFile())).use { out ->
                                    val buffer = ByteArray(8192)
                                    var length = input.read(buffer)
                                    while (length != -1) {
                                        out.write(buffer, 0, length)
                                        length = input.read(buffer)
                                    }
                                }
                            }
                        }
                        if (Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                            if (Files.mismatch(tmpFile, targetPath) == -1L) {
                                continue
                            }
                            val rel = outputRoot.relativize(targetPath)
                            val backupFile = conflictBackupRoot
                                .resolve("extend")
                                .resolve(sanitizePathToken(server))
                                .resolve("${batchTs}-${sanitizePathToken(jarFile.name)}")
                                .resolve(rel)
                                .normalize()
                            if (backupFile.startsWith(conflictBackupRoot)) {
                                backupDisplacedFileAtomically(targetPath, backupFile)
                                conflicts.add(
                                    ConflictRecord(
                                        kind = "extend",
                                        serverName = server,
                                        relativePath = rel.toString().replace('\\', '/'),
                                        activeTarget = targetPath,
                                        backupPath = backupFile
                                    )
                                )
                                LOG.warn("检测到 extend 冲突资源 [$rel]（解压 $server/${jarFile.name} 时），已备份原文件至: $backupFile")
                            }
                        }
                        Files.move(tmpFile, targetPath, StandardCopyOption.REPLACE_EXISTING)
                    } finally {
                        Files.deleteIfExists(tmpFile)
                    }
                }
            }
        }
        return conflicts
    }

    private fun backupDisplacedFileAtomically(existingTarget: Path, backupFile: Path) {
        val backupParent = backupFile.parent ?: throw IOException("无效备份路径: $backupFile")
        Files.createDirectories(backupParent)
        val tmpBackup = backupParent.resolve(".${backupFile.fileName}.${UUID.randomUUID().toString().take(8)}.tmp")
        try {
            Files.copy(existingTarget, tmpBackup, LinkOption.NOFOLLOW_LINKS, StandardCopyOption.REPLACE_EXISTING)
            Files.move(tmpBackup, backupFile, StandardCopyOption.REPLACE_EXISTING)
            if (!Files.isRegularFile(backupFile, LinkOption.NOFOLLOW_LINKS) ||
                Files.mismatch(existingTarget, backupFile) != -1L
            ) {
                throw IOException("校验冲突备份文件失败: $backupFile")
            }
        } finally {
            Files.deleteIfExists(tmpBackup)
        }
    }

    private fun appendConflictManifest(backupRoot: Path, conflicts: List<ConflictRecord>) {
        runCatching {
            Files.createDirectories(backupRoot)
            val manifestFile = backupRoot.resolve("conflict-manifest.log")
            val lines = buildString {
                for (c in conflicts) {
                    append('[')
                    append(c.kind)
                    append("] server=").append(c.serverName)
                    append(" rel=").append(c.relativePath)
                    append(" active=").append(c.activeTarget)
                    append(" backup=").append(c.backupPath)
                    append('\n')
                }
            }
            Files.writeString(
                manifestFile,
                lines,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND
            )
        }
    }

    private fun sanitizePathToken(raw: String): String =
        raw.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "unknown" }

    /**
     * Moves a JAR from `hotwebs/<server>/WEB-INF/lib/` into `external/lib/` (required by NCCloud's unified
     * middleware classloader) WITHOUT destroying data on same-name collisions or mid-copy failures:
     * - If `external/lib/<name>` already exists with identical bytes, removes the duplicate source JAR cleanly.
     * - If `external/lib/<name>` already exists with DIFFERENT bytes (e.g. two webapps bundled distinct versions),
     *   archives the displaced JAR into `external/lib/.conflict-backup/` (ignored by IDEA's non-recursive library root)
     *   and logs a warning before atomically swapping in the new JAR.
     * - Deletes [sourceFile] ONLY after the new file is durably in place and verified byte-identical.
     */
    @JvmStatic
    @Throws(IOException::class)
    fun moveHotwebArtifactSafely(sourceFile: Path, externalLibDir: Path, serverName: String = "hotweb"): Path {
        moveHotwebArtifactSafelyWithRecord(sourceFile, externalLibDir, serverName)
        return externalLibDir.toAbsolutePath().normalize().resolve(sourceFile.toAbsolutePath().normalize().fileName).normalize()
    }

    @Throws(IOException::class)
    private fun moveHotwebArtifactSafelyWithRecord(
        sourceFile: Path,
        externalLibDir: Path,
        serverName: String = "hotweb"
    ): ConflictRecord? {
        val normSource = sourceFile.toAbsolutePath().normalize()
        val normExtLib = externalLibDir.toAbsolutePath().normalize()
        Files.createDirectories(normExtLib)
        val targetPath = normExtLib.resolve(normSource.fileName).normalize()
        if (targetPath.parent != normExtLib) {
            throw IOException("非法的文件名: ${normSource.fileName}")
        }

        var conflictRecord: ConflictRecord? = null
        if (Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.mismatch(normSource, targetPath) == -1L) {
                Files.deleteIfExists(normSource)
                return null
            }
            val backupDir = normExtLib.resolve(CONFLICT_BACKUP_DIR_NAME)
            val backupFile = backupDir.resolve(
                "${System.currentTimeMillis()}-${sanitizePathToken(serverName)}-displaced-${normSource.fileName}"
            )
            backupDisplacedFileAtomically(targetPath, backupFile)
            conflictRecord = ConflictRecord(
                kind = "lib",
                serverName = serverName,
                relativePath = normSource.fileName.toString(),
                activeTarget = targetPath,
                backupPath = backupFile
            )
            LOG.warn("检测到同名但内容不同的 JAR [${normSource.fileName}]（处理 $serverName 时），已将原文件备份至: $backupFile")
        }

        val tmpTarget = normExtLib.resolve(".${normSource.fileName}.${UUID.randomUUID().toString().take(8)}.tmp")
        try {
            Files.copy(normSource, tmpTarget, LinkOption.NOFOLLOW_LINKS, StandardCopyOption.REPLACE_EXISTING)
            Files.move(tmpTarget, targetPath, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmpTarget)
        }
        if (Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS) && Files.mismatch(normSource, targetPath) == -1L) {
            Files.deleteIfExists(normSource)
        } else {
            throw IOException("校验迁移后的 JAR 文件失败，已保留源文件: $normSource")
        }
        return conflictRecord
    }

    @JvmStatic
    @Throws(IOException::class)
    fun resolveExtractionTarget(outputRoot: Path, entryName: String): Path {
        val normalizedRoot = outputRoot.toAbsolutePath().normalize()
        val target = normalizedRoot.resolve(entryName.replace('\\', '/')).normalize()
        if (!target.startsWith(normalizedRoot)) {
            throw IOException("JAR 条目越出目标目录: $entryName")
        }
        return target
    }

    /**
     * 扫描nc module
     *
     * @param modulesPath modulesPath
     * @return Map<String, List<String>>
     */
    private fun scanModules(modulesPath: String): Map<String, List<String>> {
        val jarMap = HashMap<String, List<String>>()
        val modulesFile = File(modulesPath)
        val modules = modulesFile.listFiles() ?: return jarMap
        val publicLibrarySet = ArrayList<String>()
        val privateLibrarySet = ArrayList<String>()
        val clientLibrarySet = ArrayList<String>()
        for (module in modules) {
            ProgressManager.checkCanceled()
            val modulePath = module.path
            val clientPath = modulePath + File.separator + "client"
            val privatePath = modulePath + File.separator + "META-INF"
            publicLibrarySet.addAll(scanJarAndClasses(modulePath, true, true))
            privateLibrarySet.addAll(scanJarAndClasses(privatePath, true, true))
            clientLibrarySet.addAll(scanJarAndClasses(clientPath, true, true))
        }
        jarMap[ClassPathConstantUtil.PATH_NAME_PUBLIC] = publicLibrarySet
        jarMap[ClassPathConstantUtil.PATH_NAME_PRIVATE] = privateLibrarySet
        jarMap[ClassPathConstantUtil.PATH_NAME_CLIENT] = clientLibrarySet
        return jarMap
    }


    private fun isConfigResource(name: String): Boolean {
        if (!name.startsWith("yyconfig")) {
            return false
        }
        val flag = name.contains(".xml") || name.contains(".json")
        return flag && !isSystemConfig(name)
    }

    private fun isSystemConfig(name: String): Boolean {
        val systemNames = arrayOf(
            "yyconfig/configreader/configreader.xml", "log.xml",
            "yyconfig/baseapi/baseapi.xml"
        )
        return systemNames.any { name.contains(it) }
    }
}
