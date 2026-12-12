package com.tanner.library.action

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.OrderRootType
import com.intellij.openapi.roots.libraries.Library
import com.intellij.openapi.roots.libraries.LibraryTablesRegistrar
import com.intellij.openapi.util.Computable
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFileManager
import com.tanner.base.BusinessException
import com.tanner.base.ClassPathConstantUtil
import com.tanner.base.ProjectManager
import com.tanner.base.UapHomeProfileDetector
import com.tanner.base.UapProjectEnvironment
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

object LibrariesUtil {

    data class LibraryRootEntry(
        val url: String,
        val isJarDirectory: Boolean,
        val isRecursive: Boolean = false
    )

    data class LibraryRootsSnapshot(
        val libraryRoots: Map<String, Pair<List<LibraryRootEntry>, List<LibraryRootEntry>>>,
        val existingNames: Set<String>
    )

    internal fun normalizeRootLocalPath(url: String): String {
        val extracted = VirtualFileManager.extractPath(url).substringBefore("!/").replace('\\', '/')
        return if (extracted.length > 1) extracted.trimEnd('/') else extracted
    }

    private fun parentLocalPath(normalizedPath: String): String? {
        val idx = normalizedPath.lastIndexOf('/')
        if (idx < 0) return null
        return if (idx == 0) {
            if (normalizedPath.length > 1) "/" else null
        } else {
            normalizedPath.substring(0, idx)
        }
    }

    /**
     * Determines in O(D + F) pure string operations (zero VFS lookups) which jar-directory URLs in [jarDirUrls]
     * were added recursively (i.e. at least one expanded file in [expandedFileUrls] resides in a strict subdirectory
     * below that jar-directory).
     */
    @JvmStatic
    internal fun resolveRecursiveJarDirUrls(
        jarDirUrls: List<String>,
        expandedFileUrls: List<String>
    ): Set<String> {
        if (jarDirUrls.isEmpty() || expandedFileUrls.isEmpty()) return emptySet()
        val dirPathToUrls = HashMap<String, MutableList<String>>(jarDirUrls.size * 2)
        var minDirLen = Int.MAX_VALUE
        for (dirUrl in jarDirUrls) {
            val normDir = normalizeRootLocalPath(dirUrl)
            if (normDir.isEmpty()) continue
            if (normDir.length < minDirLen) minDirLen = normDir.length
            dirPathToUrls.computeIfAbsent(normDir) { ArrayList(1) }.add(dirUrl)
        }
        if (dirPathToUrls.isEmpty()) return emptySet()

        val recursiveUrls = HashSet<String>()
        for (fileUrl in expandedFileUrls) {
            val localPath = normalizeRootLocalPath(fileUrl)
            val immediateParent = parentLocalPath(localPath) ?: continue
            var ancestor = parentLocalPath(immediateParent)
            while (ancestor != null && ancestor.length >= minDirLen) {
                val matched = dirPathToUrls[ancestor]
                if (matched != null) {
                    recursiveUrls.addAll(matched)
                    if (recursiveUrls.size == jarDirUrls.size) {
                        return recursiveUrls
                    }
                }
                ancestor = parentLocalPath(ancestor)
            }
        }
        return recursiveUrls
    }

    private fun snapshotRootEntries(lib: Library, rootType: OrderRootType): List<LibraryRootEntry> {
        val urls = lib.getUrls(rootType)
        if (urls.isEmpty()) return emptyList()
        val jarDirUrls = ArrayList<String>()
        val jarDirFlags = BooleanArray(urls.size)
        for (i in urls.indices) {
            val isJarDir = lib.isJarDirectory(urls[i], rootType)
            jarDirFlags[i] = isJarDir
            if (isJarDir) {
                jarDirUrls.add(urls[i])
            }
        }
        val recursiveJarDirs = if (jarDirUrls.isNotEmpty()) {
            val expandedUrls = lib.getFiles(rootType).map { it.url }
            resolveRecursiveJarDirUrls(jarDirUrls, expandedUrls)
        } else {
            emptySet()
        }
        return List(urls.size) { i ->
            val url = urls[i]
            val isJarDir = jarDirFlags[i]
            LibraryRootEntry(
                url = url,
                isJarDirectory = isJarDir,
                isRecursive = isJarDir && url in recursiveJarDirs
            )
        }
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
                    roots[name] = snapshotRootEntries(lib, OrderRootType.CLASSES) to
                        snapshotRootEntries(lib, OrderRootType.SOURCES)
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
            activeWebApp = env?.activeWebApp
        )
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun setLibraries(
        project: Project?,
        homePath: String?,
        activeWebApp: String?
    ) {
        val ncLibraries = ClassPathConstantUtil.getNCLibrary()
        if (homePath == null || StringUtil.isEmptyOrSpaces(homePath)) {
            throw BusinessException("请先设置home路径")
        }
        val homeFile = File(homePath)
        if (!homeFile.exists()) {
            throw BusinessException("home不存在，请检查")
        }
        ProgressManager.checkCanceled()
        val libraryPaths = computeZeroMutationLibraryPaths(homeFile.toPath(), activeWebApp)
        ProgressManager.checkCanceled()
        applyLibraries(project, ncLibraries, libraryPaths)
        recordSuccessfulLibrarySync(project, homeFile.toPath(), activeWebApp)
    }

    private fun recordSuccessfulLibrarySync(
        project: Project?,
        homeDir: Path,
        activeWebApp: String?
    ) {
        val env = UapProjectEnvironment.getInstance(project) ?: return
        val normHome = homeDir.toAbsolutePath().normalize()
        val profile = UapHomeProfileDetector.detect(normHome)
        val resolvedApp = profile.resolveActiveWebAppName(activeWebApp)
        env.lastSyncedHomePath = normHome.toString()
        env.lastSyncedWebApp = resolvedApp
        env.lastSyncedZeroMutationMode = "true"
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
            activeWebApp = env?.activeWebApp
        )
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun setLibrariesWithProgress(
        project: Project?,
        homePath: String?,
        activeWebApp: String?
    ) {
        val failure = AtomicReference<BusinessException>()
        val completed = ProgressManager.getInstance().runProcessWithProgressSynchronously(
            Runnable {
                try {
                    setLibraries(project, homePath, activeWebApp)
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
     */
    private fun setLibrary(
        urlSet: List<String>, project: Project?,
        libraryModel: Library.ModifiableModel
    ) {
        val classUrl = libraryModel.getUrls(OrderRootType.CLASSES)
        val sourceUrl = libraryModel.getUrls(OrderRootType.SOURCES)
        for (url in classUrl) {
            libraryModel.removeRoot(url, OrderRootType.CLASSES)
        }
        for (url in sourceUrl) {
            libraryModel.removeRoot(url, OrderRootType.SOURCES)
        }
        for (url in urlSet) {
            ProgressManager.checkCanceled()
            val file = File(url)
            if (file.exists()) {
                if (!file.name.endsWith("classes") && !file.name.endsWith("resources")) {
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
        WriteCommandAction.runWriteCommandAction(project, Runnable { libraryModel.commit() })
    }

    /**
     * 扫描指定目录下的lib 和classes
     */
    private fun scanJarAndClasses(
        basePath: String, libFlag: Boolean,
        classFlag: Boolean
    ): List<String> {
        val pathList = ArrayList<String>()
        val base = basePath + File.separator
        if (classFlag) {
            val classesPath = base + "classes"
            val classesFile = File(classesPath)
            if (classesFile.exists()) {
                pathList.add(classesPath)
            }
        }
        var jarPath = base
        if (libFlag) {
            jarPath += "lib"
        }
        val jarFile = File(jarPath)
        if (jarFile.exists()) {
            pathList.add(jarPath)
        }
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
     * 扫描nc module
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
}
