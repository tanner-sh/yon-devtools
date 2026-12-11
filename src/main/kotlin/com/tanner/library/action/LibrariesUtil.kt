package com.tanner.library.action

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.OrderRootType
import com.intellij.openapi.roots.libraries.Library
import com.intellij.openapi.roots.libraries.LibraryTablesRegistrar
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFileManager
import com.tanner.base.BusinessException
import com.tanner.base.ClassPathConstantUtil
import com.tanner.base.ProjectManager
import com.tanner.base.UapProjectEnvironment
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Objects
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java.util.jar.JarFile

object LibrariesUtil {

    private val LOG = Logger.getInstance(LibrariesUtil::class.java)
    const val CONFLICT_BACKUP_DIR_NAME: String = ".conflict-backup"

    @JvmStatic
    @Throws(BusinessException::class)
    fun setLibraries(project: Project?, homePath: String?) {
        //nc类路径
        val ncLibraries = ClassPathConstantUtil.getNCLibrary()
        //当前工程
        //判断nchome是否存在
        if (homePath == null || StringUtil.isEmptyOrSpaces(homePath)) {
            throw BusinessException("请先设置home路径")
        }
        val homeFile = File(homePath)
        if (!homeFile.exists()) {
            throw BusinessException("home不存在，请检查")
        }
        /*扫描 nc home */
        ProgressManager.checkCanceled()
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
        libraryPaths[ClassPathConstantUtil.PATH_NAME_FRAMEWORK] = frameworkList
        libraryPaths[ClassPathConstantUtil.PATH_NAME_MIDDLEWARE] = middlewareList
        libraryPaths[ClassPathConstantUtil.PATH_NAME_LANG] = langList
        libraryPaths[ClassPathConstantUtil.PATH_NAME_PRODUCT] = productList
        libraryPaths[ClassPathConstantUtil.PATH_NAME_EJB] = ejbList
        libraryPaths[ClassPathConstantUtil.PATH_NAME_RESOURCES] = resourcesList
        ProgressManager.checkCanceled()
        applyLibraries(project, ncLibraries, libraryPaths)
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun setLibrariesWithProgress(project: Project?, homePath: String?) {
        val failure = AtomicReference<BusinessException>()
        val completed = ProgressManager.getInstance().runProcessWithProgressSynchronously(
            Runnable {
                try {
                    setLibraries(project, homePath)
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
        val hotwebsPath = homePath + File.separator + "hotwebs"
        for (server in webServers) {
            ProgressManager.checkCanceled()
            val hotwebFile = File(
                hotwebsPath + File.separator + server + File.separator + "WEB-INF" + File.separator
                        + "lib"
            )
            val externalFile = File(externalPath + File.separator + "lib")
            if (!hotwebFile.exists() || !externalFile.exists()) {
                continue
            }
            val files = hotwebFile.listFiles() ?: continue
            val isNCCloudFlag = server == "nccloud" || server == "fbip"
            val jarBuffer = StringBuilder()
            for (file in files) {
                ProgressManager.checkCanceled()
                if (!file.isFile) continue
                try {
                    //nccloud的jar需要解压提取鉴权文件
                    if (file.name.endsWith("jar") && !file.name.contains("_src")) {
                        jarBuffer.append(",").append(file.name)
                        if (isNCCloudFlag) {
                            unZip(homePath, server, file)
                        }
                    }
                    moveHotwebArtifactSafely(file.toPath(), externalFile.toPath(), server)
                } catch (e: IOException) {
                    LOG.warn("转移 hotwebs/$server/WEB-INF/lib 文件失败 (${file.path}): ${e.message}", e)
                }
            }
            //复制classes文件夹到external目录下
            try {
                val fromPath = File(hotwebsPath + File.separator + server + File.separator + "WEB-INF" + File.separator + "classes")
                if (fromPath.exists()) {
                    val toPath = File(externalPath + File.separator + "classes")
                    FileUtil.copyFileOrDir(fromPath, toPath)
                    for (file in Objects.requireNonNull(fromPath.listFiles())) {
                        FileUtil.delete(file)
                    }
                }
            } catch (e: IOException) {
                LOG.warn("转移 hotwebs/$server/WEB-INF/classes 失败: ${e.message}", e)
            }
            var str = jarBuffer.toString()
            if (str.startsWith(",")) {
                str = str.substring(1)
                when (server) {
                    "nccloud" -> UapProjectEnvironment.getInstance(project)?.nccloudJar = str
                    "ncchr" -> UapProjectEnvironment.getInstance(project)?.ncchrJAR = str
                }
            }
        }
    }

    /**
     * 读取jar包
     *
     * @param jarFile jarFile
     */
    @Throws(IOException::class)
    private fun unZip(homePath: String, server: String, jarFile: File) {
        val outputRoot = Path.of(homePath, "hotwebs", server, "WEB-INF", "extend")
            .toAbsolutePath().normalize()
        JarFile(jarFile.path).use { jar ->
            val entries = jar.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) {
                    continue
                }
                val name = entry.name
                if (isConfigResource(name)) {
                    val file = resolveExtractionTarget(outputRoot, name).toFile()
                    if (!file.exists()) {
                        val parent = file.parentFile
                        if (parent == null || (!parent.mkdirs() && !parent.isDirectory)) {
                            throw IOException("无法创建解压目录: $parent")
                        }
                    }
                    jar.getInputStream(entry).use { inputStream ->
                        BufferedInputStream(inputStream).use { input ->
                            BufferedOutputStream(FileOutputStream(file)).use { out ->
                                val buffer = ByteArray(8192)
                                var length = input.read(buffer)
                                while (length != -1) {
                                    out.write(buffer, 0, length)
                                    length = input.read(buffer)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Moves a JAR from `hotwebs/<server>/WEB-INF/lib/` into `external/lib/` (required by NCCloud's unified
     * middleware classloader) WITHOUT destroying data on same-name collisions or mid-copy failures:
     * - If `external/lib/<name>` already exists with identical bytes, removes the duplicate source JAR cleanly.
     * - If `external/lib/<name>` already exists with DIFFERENT bytes (e.g. two webapps bundled distinct versions),
     *   archives the displaced JAR into `external/lib/.conflict-backup/` (ignored by IDEA's non-recursive library root)
     *   and logs a warning before atomically swapping in the new JAR.
     * - Deletes [sourceFile] ONLY after the new file is durably in place.
     */
    @JvmStatic
    @Throws(IOException::class)
    fun moveHotwebArtifactSafely(sourceFile: Path, externalLibDir: Path, serverName: String = "hotweb"): Path {
        val normSource = sourceFile.toAbsolutePath().normalize()
        val normExtLib = externalLibDir.toAbsolutePath().normalize()
        Files.createDirectories(normExtLib)
        val targetPath = normExtLib.resolve(normSource.fileName).normalize()
        if (targetPath.parent != normExtLib) {
            throw IOException("非法的文件名: ${normSource.fileName}")
        }

        if (Files.isRegularFile(targetPath)) {
            if (Files.mismatch(normSource, targetPath) == -1L) {
                Files.deleteIfExists(normSource)
                return targetPath
            }
            val backupDir = normExtLib.resolve(CONFLICT_BACKUP_DIR_NAME)
            Files.createDirectories(backupDir)
            val backupFile = backupDir.resolve("${System.currentTimeMillis()}-${serverName}-displaced-${normSource.fileName}")
            Files.copy(targetPath, backupFile, StandardCopyOption.REPLACE_EXISTING)
            LOG.warn("检测到同名但内容不同的 JAR [${normSource.fileName}]（处理 $serverName 时），已将原文件备份至: $backupFile")
        }

        val tmpTarget = normExtLib.resolve(".${normSource.fileName}.${UUID.randomUUID().toString().take(8)}.tmp")
        try {
            Files.copy(normSource, tmpTarget, StandardCopyOption.REPLACE_EXISTING)
            Files.move(tmpTarget, targetPath, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmpTarget)
        }
        if (Files.isRegularFile(targetPath)) {
            Files.deleteIfExists(normSource)
        }
        return targetPath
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
