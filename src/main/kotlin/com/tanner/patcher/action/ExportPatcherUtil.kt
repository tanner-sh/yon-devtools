package com.tanner.patcher.action

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.module.LanguageLevelUtil
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.module.ModuleUtil
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.CompilerModuleExtension
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.tanner.base.BusinessException
import com.tanner.base.ConfigureFileUtil
import com.tanner.base.ModuleRootUtil
import com.tanner.base.XmlUtil
import com.tanner.base.YonDevToolsPaths
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.text.MessageFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Objects
import java.util.UUID
import java.util.regex.Pattern

/**
 * 补丁导出工具类
 */
class ExportPatcherUtil @JvmOverloads @Throws(BusinessException::class) constructor(
    project: Project?,
    selectedFiles: Array<VirtualFile>?,
    exportPath: String,
    patchName: String?,
    srcFlag: Boolean,
    webServerName: String?,
    cloudFlag: Boolean,
    projectName: String?,
    needDeploy: Boolean,
    needClearSwingCache: Boolean,
    needClearBrowserCache: Boolean,
    functionDescription: String?,
    configDescription: String?,
    developer: String?,
    uapVersion: String?,
    explicitPackType: WebAppPackType? = null,
    private val compression: Int = -1,
    shortName: Boolean = false
) {

    enum class WebAppPackType {
        NCCLOUD,
        FBIP,
        NCCHR,
        GENERIC_WEB
    }

    /**
     * 导出变量
     **/
    private val project: Project
    private val selectedFiles: Array<VirtualFile>
    private val targetZipPath: Path
    var exportPath: String = ""
        private set
    private val patchName: String?
    private val srcFlag: Boolean
    private val projectName: String?
    private val needDeploy: Boolean
    private val needClearSwingCache: Boolean
    private val needClearBrowserCache: Boolean
    private var webServerName: String = File.separator + "nccloud"
    private var targetWebAppName: String = "nccloud"
    private var packType: WebAppPackType = WebAppPackType.NCCLOUD
    private var cloudFlag: Boolean
    private var functionDescription: String
    private var configDescription: String
    var zipName: String = ""
        private set
    private var stagingOwned = false
    data class PreviewRow(val source: Path, val target: String, val problem: String? = null)

    private var previewRows: MutableList<PreviewRow>? = null

    fun preview(indicator: ProgressIndicator): List<PreviewRow> {
        val rows = ArrayList<PreviewRow>()
        val originalCloud = cloudFlag
        val previousPath = exportPath
        exportedTargetOrigins.clear()
        previewRows = rows
        exportPath = targetZipPath.toString()
        try {
            writePatch(indicator, false)
            return rows
        } finally {
            previewRows = null
            exportPath = previousPath
            cloudFlag = originalCloud
            exportedTargetOrigins.clear()
        }
    }

    private var exportedFiles = 0
    private val exportedTargetOrigins = HashMap<Path, Path>()

    init {
        // 与原 Objects.requireNonNull(project) 一致：空 project 直接抛出 NullPointerException
        this.project = project ?: throw NullPointerException()
        this.selectedFiles = selectedFiles?.clone() ?: emptyArray()
        validateFileNamePart(patchName, "patcher name")
        validateFileNamePart(developer, "developer")
        validateFileNamePart(uapVersion, "uapVersion")
        val simpleDateFormat = SimpleDateFormat("yyyyMMdd")
        val dateStr = simpleDateFormat.format(Date())
        val basePath = Path.of(exportPath).toAbsolutePath().normalize()
        val archiveBaseName = "patch_" + uapVersion + "_" + dateStr + "_" + developer
        val name = if (shortName) "$patchName.zip" else "${archiveBaseName}_$patchName.zip"
        val resolvedZipPath = basePath.resolve(name).normalize()
        if (basePath != resolvedZipPath.parent) {
            throw BusinessException("invalid export path")
        }
        this.targetZipPath = resolvedZipPath
        this.exportPath = ""
        this.patchName = patchName
        this.srcFlag = srcFlag
        if (webServerName != null && !StringUtil.isEmptyOrSpaces(webServerName)) {
            val normalizedServerName = if (webServerName.startsWith(File.separator))
                webServerName.substring(1) else webServerName
            validateFileNamePart(normalizedServerName, "server name")
            this.targetWebAppName = normalizedServerName
            this.webServerName = File.separator + normalizedServerName
        }
        this.packType = explicitPackType ?: inferWebAppPackType(this.targetWebAppName)
        if (cloudFlag && this.packType == WebAppPackType.GENERIC_WEB) {
            throw BusinessException(
                "不支持的云端补丁目标应用「${this.targetWebAppName}」：无法识别打包类型（支持 nccloud* / fbip* / ncchr*，或显式指定打包类型）"
            )
        }
        this.cloudFlag = cloudFlag
        this.projectName = projectName
        this.needDeploy = needDeploy
        this.needClearSwingCache = needClearSwingCache
        this.needClearBrowserCache = needClearBrowserCache
        this.functionDescription = ""
        if (functionDescription != null && !StringUtil.isEmptyOrSpaces(functionDescription)) {
            this.functionDescription = toMarkdownList(functionDescription)
        }
        this.configDescription = ""
        if (configDescription != null && !StringUtil.isEmptyOrSpaces(configDescription)) {
            this.configDescription = toMarkdownList(configDescription)
        }
    }

    /**
     * 导出补丁
     *
     * @throws Exception Exception
     */
    @JvmOverloads
    @Throws(Exception::class)
    fun exportPatcher(progressIndicator: ProgressIndicator, replaceExisting: Boolean = false) {
        exportedFiles = 0
        exportedTargetOrigins.clear()
        zipName = ""
        prepareStaging()
        try {
            writePatch(progressIndicator, replaceExisting)
        } finally {
            cleanupStaging()
        }
    }

    /**
     * 补丁压缩包的目标路径
     */
    val zipPath: Path
        get() = targetZipPath

    private data class ModuleSnapshot(
        val name: String,
        val primaryContentRoot: Path?,
        val contentRoots: List<Path>,
        val prodSourceRoots: List<Path>,
        val testSourceRoots: List<Path>,
        val prodOutputDir: Path?,
        val testOutputDir: Path?
    )

    private data class SelectedEntrySnapshot(
        val path: Path,
        val isDirectory: Boolean,
        val moduleName: String
    )

    private data class ExportProjectSnapshot(
        val javaVersion: String,
        val modulesByName: Map<String, ModuleSnapshot>,
        val selectedEntries: List<SelectedEntrySnapshot>
    )

    @Throws(BusinessException::class)
    private fun captureProjectSnapshot(progressIndicator: ProgressIndicator): ExportProjectSnapshot {
        return ApplicationManager.getApplication().runReadAction(ThrowableComputable<ExportProjectSnapshot, BusinessException> {
            progressIndicator.checkCanceled()
            if (project.isDisposed) {
                throw BusinessException("当前项目已关闭，已中止补丁导出")
            }
            val modules = ModuleManager.getInstance(project).modules
            if (modules.isEmpty()) {
                throw BusinessException("No module found in current project")
            }
            val languageLevel = LanguageLevelUtil.getEffectiveLanguageLevel(modules[0])
            val javaVersion = languageLevel.toJavaVersion().toString()

            val modulesByName = LinkedHashMap<String, ModuleSnapshot>(modules.size)
            for (module in modules) {
                progressIndicator.checkCanceled()
                val rootMgr = ModuleRootManager.getInstance(module)
                val primaryRoot = ModuleRootUtil.findPrimaryContentRoot(module)
                    ?.path?.let { Path.of(it).toAbsolutePath().normalize() }
                val contentRoots = LinkedHashSet<Path>()
                rootMgr.contentRoots.forEach { contentRoots.add(Path.of(it.path).toAbsolutePath().normalize()) }
                if (primaryRoot != null) {
                    contentRoots.add(primaryRoot)
                }
                val prodSourceRoots = rootMgr.getSourceRoots(false)
                    .map { Path.of(it.path).toAbsolutePath().normalize() }
                val prodSet = prodSourceRoots.toSet()
                val testSourceRoots = rootMgr.getSourceRoots(true)
                    .map { Path.of(it.path).toAbsolutePath().normalize() }
                    .filter { it !in prodSet }
                val compilerExt = CompilerModuleExtension.getInstance(module)
                val prodOut = compilerExt?.compilerOutputPath?.path?.let { Path.of(it).toAbsolutePath().normalize() }
                val testOut = compilerExt?.compilerOutputPathForTests?.path?.let { Path.of(it).toAbsolutePath().normalize() }

                modulesByName[module.name] = ModuleSnapshot(
                    name = module.name,
                    primaryContentRoot = primaryRoot,
                    contentRoots = contentRoots.toList(),
                    prodSourceRoots = prodSourceRoots,
                    testSourceRoots = testSourceRoots,
                    prodOutputDir = prodOut,
                    testOutputDir = testOut
                )
            }

            val selectedEntries = ArrayList<SelectedEntrySnapshot>(selectedFiles.size)
            for (file in selectedFiles) {
                progressIndicator.checkCanceled()
                if (!file.isValid) {
                    throw BusinessException("所选文件已失效: ${file.path}")
                }
                val selectedModule = ModuleUtil.findModuleForFile(file, project)
                    ?: throw BusinessException("File is not in a module: " + file.path)
                selectedEntries.add(
                    SelectedEntrySnapshot(
                        path = Path.of(file.path).toAbsolutePath().normalize(),
                        isDirectory = file.isDirectory,
                        moduleName = selectedModule.name
                    )
                )
            }

            ExportProjectSnapshot(
                javaVersion = javaVersion,
                modulesByName = modulesByName,
                selectedEntries = selectedEntries
            )
        })
    }

    @Throws(Exception::class)
    private fun writePatch(progressIndicator: ProgressIndicator, replaceExisting: Boolean) {
        val snapshot = captureProjectSnapshot(progressIndicator)
        val javaVersion = snapshot.javaVersion
        //选取文件路径和模块之间的关系
        val modulePathMap = LinkedHashMap<String, MutableSet<String>>()
        val explicitlySelectedPaths = snapshot.selectedEntries
            .filter { !it.isDirectory }
            .map { it.path }
            .toSet()
        for (entry in snapshot.selectedEntries) {
            progressIndicator.checkCanceled()
            if (project.isDisposed) {
                throw BusinessException("当前项目已关闭，已中止补丁导出")
            }
            val selectedMod = snapshot.modulesByName.getValue(entry.moduleName)
            val fileList = getAllFileList(entry.path.toString(), selectedMod)
            val fileUrlSet = modulePathMap.getOrPut(entry.moduleName) { LinkedHashSet() }
            for (str in fileList) {
                progressIndicator.checkCanceled()
                getFileUrl(str, fileUrlSet, selectedMod)
            }
        }
        //进度条设定
        var allCount = 0
        for (fileUrlSet in modulePathMap.values) {
            allCount += fileUrlSet.size
        }
        progressIndicator.isIndeterminate = allCount == 0
        //收集导出的文件
        val classNameSet = HashSet<String>()
        val moduleSet = HashSet<String>()
        var count = 1
        var moduleIndex = 1
        LOG.info("Start patch export, module count: " + modulePathMap.size)
        for ((moduleName, fileUrlSet) in modulePathMap) {
            if (project.isDisposed) {
                throw BusinessException("当前项目已关闭，已中止补丁导出")
            }
            val module = snapshot.modulesByName.getValue(moduleName)
            LOG.info("Export module " + moduleIndex + ": " + moduleName + ", file count: " + fileUrlSet.size)
            val outPath = module.prodOutputDir
            val ncModuleName = getNCModuleName(module)
            for (fileUrl in fileUrlSet) {
                progressIndicator.checkCanceled()
                if (project.isDisposed) {
                    throw BusinessException("当前项目已关闭，已中止补丁导出")
                }
                val fromFile = File(fileUrl)
                val fileName = fromFile.name
                val isExplicitFile = fromFile.toPath().toAbsolutePath().normalize() in explicitlySelectedPaths
                try {
                    if (checkOrSkipTestContent(module, fromFile, isExplicitFile)) {
                        continue
                    }
                    if (fileName.endsWith(TYPE_JAVA)) {//导出java文件
                        if (outPath == null) {
                            throw BusinessException("please set output folder or rebuild module ! module:$moduleName")
                        }
                        val exportedClassName = exportJava(
                            module = module,
                            moduleName = moduleName,
                            ncModuleName = ncModuleName,
                            compilerOutputUrl = outPath.toString(),
                            fromFile = fromFile,
                            explicitlySelected = isExplicitFile
                        ) ?: continue
                        classNameSet.add(exportedClassName)
                    } else if (fileName.endsWith(TYPE_XML)) {//导出xml文件
                        exportXml(module, moduleName, ncModuleName, fromFile, isExplicitFile)
                    } else if (fileName.endsWith(TYPE_UPM) || fileName.endsWith(TYPE_REST)) {//upm文件
                        exportUpm(moduleName, ncModuleName, fromFile)
                    } else if (fileName.endsWith(TYPE_BMF) || fileName.endsWith(TYPE_BPF)) {//导出元数据文件
                        exportMetaFile(module, moduleName, ncModuleName, fromFile)
                    } else if (fileName.endsWith(TYPE_PROPERTIES)) {//导出多语文件
                        exportProperties(module, moduleName, fromFile)
                    } else if (fileName.endsWith(TYPE_OPENAPI_MD)) {
                        exportOpenApiMD(module, moduleName, fromFile)
                    }
                } catch (error: BusinessException) {
                    val rows = previewRows ?: throw error
                    rows.add(PreviewRow(fromFile.toPath(), "", error.message ?: "无法导出"))
                }
                if (allCount > 0) {
                    progressIndicator.fraction = count.toDouble() / allCount
                }
                LOG.debug("Patch output $count/$allCount: $fileUrl")
                count++
            }
            LOG.info("Finished module " + moduleName + ", file count: " + fileUrlSet.size)
            moduleIndex++
            //收集修改的module
            if (ncModuleName != null && !StringUtil.isEmptyOrSpaces(ncModuleName)) {
                moduleSet.add(ncModuleName)
            }
        }
        moduleIndex -= 1
        count -= 1
        LOG.info("Finished patch export, module count: $moduleIndex, file count: $count")
        if (previewRows != null) return
        if (exportedFiles == 0) {
            throw BusinessException("没有可导出的补丁文件，请检查文件类型与目录")
        }
        progressIndicator.checkCanceled()
        if (project.isDisposed) {
            throw BusinessException("当前项目已关闭，已中止补丁导出")
        }
        //创建ncm日志文件（根据打包类型判定，解耦具体备用应用名如 nccloud1 / fbip2 / ncchr_uat）
        if (packType == WebAppPackType.NCCLOUD || packType == WebAppPackType.NCCHR || packType == WebAppPackType.FBIP) {
            //修改模块包含对应的web服务
            moduleSet.add(targetWebAppName)
            createNMCLog(moduleSet, classNameSet)
        }
        //导出readme
        createReadMe(moduleSet, javaVersion)
        //创建zip压缩包（直接从系统临时目录输出至目标目录，不在用户目录产生半成品文件夹）
        zipName = ZipUtil.toZip(Path.of(exportPath), targetZipPath, replaceExisting, compression)
    }

    @Throws(Exception::class)
    private fun prepareStaging() {
        val staging = YonDevToolsPaths.createTempPatchStagingDir().toAbsolutePath().normalize()
        this.exportPath = staging.toString()
        this.stagingOwned = true
    }

    fun cleanupStaging() {
        if (!stagingOwned || StringUtil.isEmptyOrSpaces(exportPath)) {
            return
        }
        val staging = Path.of(exportPath).toAbsolutePath().normalize()
        YonDevToolsPaths.deleteRecursivelyQuietly(staging)
        stagingOwned = false
    }

    @Throws(BusinessException::class)
    private fun createReadMe(moduleSet: Set<String>, javaVersion: String) {
        //输出readme
        val configureFileUtil = ConfigureFileUtil()
        val readmeFile = File(exportPath + File.separator + "README.md")
        val template = configureFileUtil.readTemplate("README.md")
        val moduleName = moduleSet.joinToString(",")
        val dateStr = SimpleDateFormat("yyyy-MM-dd").format(Date())
        val userName = System.getenv().getOrDefault("USER", "unknown")
        val content = MessageFormat.format(
            template, this.patchName, javaVersion, this.projectName,
            moduleName, this.needDeploy, this.needClearSwingCache, this.needClearBrowserCache,
            this.functionDescription, this.configDescription, dateStr, userName
        )
        configureFileUtil.outFile(readmeFile, content, "UTF-8", true)
    }

    /**
     * 创建nmc日志
     *
     * @param moduleSet    moduleSet
     * @param classNameSet classNameSet
     */
    @Throws(BusinessException::class)
    private fun createNMCLog(moduleSet: Set<String>, classNameSet: Set<String>) {
        val time = System.currentTimeMillis()
        val date = Date(time)
        val sd = SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
        val dateStr = sd.format(date)
        val id = UUID.randomUUID().toString()
        val util = ConfigureFileUtil()
        //输出install
        val installFile = File(exportPath + File.separator + "installpatch.xml")
        var s = ""
        if (!cloudFlag) {
            s = """
                <copy>
                        <from>/replacement/modules/</from>
                        <to>/modules/</to>
                    </copy>
                    <copy>
                        <from>/replacement/hotwebs/</from>
                        <to>/hotwebs/</to>
                    </copy>""".trimIndent()
        }
        var template = util.readTemplate("installpatch.xml")
        var content = MessageFormat.format(template, s)
        util.outFile(installFile, content, "UTF-8", false)
        //输出metadata
        val modifyClasses = classNameSet
            .filter { it.endsWith(TYPE_JAVA) }//暂时只记录java文件
            .joinToString(",") { it.replace(TYPE_JAVA, "") }
        val modifyModules = moduleSet.joinToString(",")
        val metadataFile = File(exportPath + File.separator + "packmetadata.xml")
        template = util.readTemplate("packmetadata.xml")
        content = MessageFormat.format(template, modifyClasses, modifyModules, patchName, id, dateStr)
        util.outFile(metadataFile, content, "UTF-8", false)
    }

    /**
     * 获取nc模块名称
     */
    private fun getNCModuleName(module: ModuleSnapshot): String? {
        var ncModuleName: String? = null
        try {
            val moduleRoot = module.primaryContentRoot ?: return null
            val file = moduleRoot.resolve("META-INF").resolve(FILE_MODULE).toFile()
            if (file.exists()) {
                FileInputStream(file).use { input ->
                    val doc = XmlUtil.parseWithRestrictedDoctype(input)
                    val root = doc.documentElement
                    ncModuleName = root.getAttribute(NAME_MODULE)
                }
            }
        } catch (ignored: Exception) {
            //抛错就认为不是nc项目
        }
        return ncModuleName
    }

    /**
     * Returns `true` if [fromFile] resides inside test sources or test resources (and should be skipped during
     * directory export), or throws [BusinessException] if the user explicitly selected that test file directly.
     */
    private fun checkOrSkipTestContent(module: ModuleSnapshot, fromFile: File, explicitlySelected: Boolean): Boolean {
        val normFile = fromFile.toPath().toAbsolutePath().normalize()
        val inIdeaTestRoot = module.testSourceRoots.any { normFile.startsWith(it) }
        val matchedContentRoot = findEnclosingContentRoot(module, normFile)
        val relFromContent = matchedContentRoot?.relativize(normFile)?.toString()?.replace('\\', '/')
        val inTestPathConvention = relFromContent != null && isTestRelativePath(relFromContent)

        if (inIdeaTestRoot || inTestPathConvention) {
            if (explicitlySelected) {
                throw BusinessException("测试源码或测试资源文件不支持导出到补丁包: ${fromFile.path}")
            }
            return true
        }
        return false
    }

    /**
     * 导出xml文件（使用 IDEA 模块 SourceRoot / ContentRoot 计算相对路径，避免工作区父目录含 `src` 导致错位，并排除测试资源）
     */
    @Throws(Exception::class)
    private fun exportXml(
        module: ModuleSnapshot,
        moduleName: String,
        ncModuleName: String?,
        fromFile: File,
        explicitlySelected: Boolean
    ) {
        if (fromFile.exists()) {
            if (checkOrSkipTestContent(module, fromFile, explicitlySelected)) {
                return
            }
            val doc = FileInputStream(fromFile).use { XmlUtil.parseWithRestrictedDoctype(it) }
            val root = doc.documentElement

            var toPath: String? = null
            var relativeTarget: String? = null
            if ("actions" == root.tagName || "authorizes" == root.tagName) {//鉴权文件
                toPath = exportPath + PATH_REPLACEMENT + PATH_HOTWEBS + webServerName + PATH_WEB_INF +
                        PATH_EXTEND
                relativeTarget = resolveXmlOrResourceRelativeUnderSrc(module, fromFile, stripPrefixes = listOf("client/"))
            } else if ("beans" == root.tagName) {//nc client ui 配置文件
                requireNcModuleName(ncModuleName, fromFile)
                toPath = exportPath + PATH_REPLACEMENT + PATH_MODULES + File.separator + ncModuleName +
                        File.separator + PATH_CLIENT + PATH_CLASSES
                relativeTarget = resolveXmlOrResourceRelativeUnderSrc(module, fromFile, stripPrefixes = listOf("client/"))
            } else if ("mapper" == root.tagName) {//mapper文件
                var path = ""
                if (packType == WebAppPackType.NCCHR) {
                    path = PATH_REPLACEMENT + PATH_HOTWEBS
                }
                toPath = exportPath + path + webServerName + PATH_WEB_INF + PATH_CLASSES + PATH_MAPPER
                relativeTarget = resolveXmlOrResourceRelativeUnderSrc(
                    module,
                    fromFile,
                    stripPrefixes = listOf("main/resources/mapper/", "resources/mapper/", "mapper/")
                )
            }
            if (StringUtil.isNotEmpty(toPath) && !relativeTarget.isNullOrEmpty()) {
                outPatcher(moduleName, fromFile.path, toPath + relativeTarget)
            }
        }
    }

    /**
     * Resolves an XML / resource file's relative path inside its IDEA source/resource root or module content root,
     * returning a leading-[File.separator] relative path after stripping any matching [stripPrefixes].
     */
    private fun resolveXmlOrResourceRelativeUnderSrc(
        module: ModuleSnapshot,
        fromFile: File,
        stripPrefixes: List<String>
    ): String {
        val normFile = fromFile.toPath().toAbsolutePath().normalize()
        val matchedContentRoot = findEnclosingContentRoot(module, normFile)

        // 1. Prefer IDEA's deepest configured PRODUCTION source or resource root (excluding test roots!)
        val sourceRootPath = module.prodSourceRoots
            .filter { normFile.startsWith(it) }
            .maxByOrNull { it.nameCount }

        var slashRel: String? = null
        if (sourceRootPath != null && normFile != sourceRootPath) {
            slashRel = sourceRootPath.relativize(normFile).toString().replace('\\', '/').takeIf { it.isNotBlank() }
        }
        // 2. Fallback: parse relative to the enclosing IDEA module content root (immune to `/src/` above workspace)
        if (slashRel == null && matchedContentRoot != null) {
            val relFromContent = matchedContentRoot.relativize(normFile).toString().replace('\\', '/')
            slashRel = extractAfterSrcSegment(relFromContent) ?: relFromContent
        }
        val cleanRel = slashRel?.trimStart('/')
            ?: throw BusinessException("无法识别 XML 文件在模块 [${module.name}] 中的源码或资源根路径: ${fromFile.path}")

        var stripped = cleanRel
        for (prefix in stripPrefixes) {
            if (stripped.startsWith(prefix)) {
                stripped = stripped.removePrefix(prefix)
                break
            }
        }
        return File.separator + stripped.replace('/', File.separatorChar)
    }

    private fun findEnclosingContentRoot(module: ModuleSnapshot, normalizedFile: Path): Path? =
        module.contentRoots
            .filter { normalizedFile.startsWith(it) }
            .maxByOrNull { it.nameCount }

    private fun moduleRelativeParentSlashPath(module: ModuleSnapshot, fromFile: File): String? {
        val normParent = fromFile.parentFile?.toPath()?.toAbsolutePath()?.normalize() ?: return null
        val contentRoot = findEnclosingContentRoot(module, normParent) ?: return null
        return "/" + contentRoot.relativize(normParent).toString().replace('\\', '/').trimStart('/')
    }

    /**
     * 导出openapi中的md描述文件
     */
    @Throws(Exception::class)
    private fun exportOpenApiMD(module: ModuleSnapshot, moduleName: String, fromFile: File) {
        val relParent = moduleRelativeParentSlashPath(module, fromFile)
            ?: fromFile.parent.replace('\\', '/')
        val marker = "/openapi"
        val openApiIndex = relParent.indexOf(marker)
        if (openApiIndex < 0) {
            throw BusinessException("OpenAPI 文件不在 openapi 目录中: $fromFile")
        }
        val relativeParent = relParent.substring(openApiIndex + marker.length)
            .replace('/', File.separatorChar)
        val toPath = exportPath + PATH_REPLACEMENT + relativeParent + File.separator + fromFile.name
        outPatcher(moduleName, fromFile.path, toPath)
    }

    /**
     * 导出元数据文件
     */
    @Throws(Exception::class)
    private fun exportMetaFile(module: ModuleSnapshot, moduleName: String, ncModuleName: String?, fromFile: File) {
        requireNcModuleName(ncModuleName, fromFile)
        val fileName = fromFile.name
        val relParent = moduleRelativeParentSlashPath(module, fromFile)
            ?: fromFile.parent.replace('\\', '/')
        var toPath = exportPath + PATH_REPLACEMENT + PATH_MODULES + File.separator + ncModuleName + PATH_METADATA
        var componentPath = ""
        val marker = "/METADATA"
        val idx = relParent.indexOf(marker)
        if (idx >= 0) {
            componentPath = relParent.substring(idx + marker.length).replace('/', File.separatorChar)
        }
        toPath += componentPath + File.separator + fileName
        outPatcher(moduleName, fromFile.path, toPath)
    }

    /**
     * 导出多语文件
     */
    @Throws(Exception::class)
    private fun exportProperties(module: ModuleSnapshot, moduleName: String, fromFile: File) {
        val fileName = fromFile.name
        val relParent = moduleRelativeParentSlashPath(module, fromFile)
            ?: fromFile.parent.replace('\\', '/')
        var toPath = exportPath + PATH_REPLACEMENT + PATH_RESOURCES
        var componentPath = ""
        val marker = "/resources"
        val idx = relParent.indexOf(marker)
        if (idx >= 0) {
            componentPath = relParent.substring(idx + marker.length).replace('/', File.separatorChar)
        }
        toPath += componentPath + File.separator + fileName
        outPatcher(moduleName, fromFile.path, toPath)
    }

    /**
     * 导出uppm文件
     */
    @Throws(Exception::class)
    private fun exportUpm(moduleName: String, ncModuleName: String?, fromFile: File) {
        requireNcModuleName(ncModuleName, fromFile)
        val fileName = fromFile.name
        val toPath = exportPath + PATH_REPLACEMENT + PATH_MODULES + File.separator + ncModuleName + PATH_META_INF
        outPatcher(moduleName, fromFile.path, toPath + File.separator + fileName)
    }

    private data class ResolvedJavaSource(
        val tier: String?,          // "client", "public", "private", or null (Maven/standard web)
        val packageRelativeJava: String // always starts with File.separator, e.g. "/nc/vo/Demo.java"
    )

    /**
     * Resolves a `.java` file's NC source tier (`client` / `public` / `private`) and package-relative path
     * using IDEA's configured module source roots and content roots rather than splitting the raw OS path on `/src`
     * (which breaks whenever an ancestor folder above the workspace is also named `src`).
     */
    private fun resolveJavaSourceLayout(
        module: ModuleSnapshot,
        fromFile: File,
        explicitlySelected: Boolean
    ): ResolvedJavaSource? {
        val normFile = fromFile.toPath().toAbsolutePath().normalize()
        if (checkOrSkipTestContent(module, fromFile, explicitlySelected)) {
            return null
        }
        val matchedContentRoot = findEnclosingContentRoot(module, normFile)
        val relFromContentNorm = matchedContentRoot
            ?.let { it.relativize(normFile).toString().replace('\\', '/') }

        // 1. Prefer IDEA's deepest configured production Java source root for this file
        val sourceRootPath = module.prodSourceRoots
            .filter { normFile.startsWith(it) }
            .maxByOrNull { it.nameCount }

        if (sourceRootPath != null && normFile != sourceRootPath) {
            val relToSrcRoot = sourceRootPath.relativize(normFile).toString().replace('\\', '/')
            if (relToSrcRoot.isNotBlank()) {
                val srcRootNorm = sourceRootPath.toString().replace('\\', '/').trimEnd('/')
                val srcRootRel = matchedContentRoot?.let { cr ->
                    if (sourceRootPath.startsWith(cr)) cr.relativize(sourceRootPath).toString().replace('\\', '/') else srcRootNorm
                } ?: srcRootNorm

                return parseTierAndPackageFromRelative(srcRootRel, relToSrcRoot)
            }
        }

        // 2. Fallback: parse relative to the enclosing IDEA module content root (immune to `/src/` above workspace!)
        if (relFromContentNorm != null) {
            extractAfterSrcSegment(relFromContentNorm)?.let { afterSrc ->
                return parseTierAndPackageFromRelative("", afterSrc)
            }
        }

        throw BusinessException("无法识别 Java 文件在模块 [${module.name}] 中的源码根路径，请检查模块 Sources 配置: ${fromFile.path}")
    }

    private fun parseTierAndPackageFromRelative(sourceRootHint: String, relativeUnderRoot: String): ResolvedJavaSource {
        var rel = relativeUnderRoot.trimStart('/')
        val hintSegments = sourceRootHint.split('/').filter { it.isNotEmpty() }
        var tier: String? = when {
            hintSegments.lastOrNull() == "client" -> "client"
            hintSegments.lastOrNull() == "public" -> "public"
            hintSegments.lastOrNull() == "private" -> "private"
            else -> null
        }

        when {
            rel.startsWith("client/") -> {
                tier = "client"
                rel = rel.removePrefix("client/")
            }
            rel.startsWith("public/") -> {
                tier = "public"
                rel = rel.removePrefix("public/")
            }
            rel.startsWith("private/") -> {
                tier = "private"
                rel = rel.removePrefix("private/")
            }
            rel.startsWith("main/java/") -> {
                rel = rel.removePrefix("main/java/")
            }
        }
        val nativeRel = File.separator + rel.replace('/', File.separatorChar)
        return ResolvedJavaSource(tier = tier, packageRelativeJava = nativeRel)
    }

    private fun extractAfterSrcSegment(moduleRelativeSlashPath: String): String? {
        val normalized = moduleRelativeSlashPath.trimStart('/')
        if (normalized.startsWith("src/")) {
            return normalized.removePrefix("src/")
        }
        val markerIdx = normalized.indexOf("/src/")
        if (markerIdx >= 0) {
            return normalized.substring(markerIdx + "/src/".length)
        }
        return null
    }

    /**
     * 导出java文件，返回用于记录 packmetadata.xml 的相对类名（如 `nc.vo.demo.DemoVO.java`），跳过测试类时返回 `null`。
     */
    @Throws(Exception::class)
    private fun exportJava(
        module: ModuleSnapshot,
        moduleName: String,
        ncModuleName: String?,
        compilerOutputUrl: String,
        fromFile: File,
        explicitlySelected: Boolean
    ): String? {
        val resolved = resolveJavaSourceLayout(module, fromFile, explicitlySelected) ?: return null
        val javaName = resolved.packageRelativeJava
        val className = javaName.substring(0, javaName.length - TYPE_JAVA.length) + TYPE_CLASS

        val toPath: String = if (ncModuleName != null && !StringUtil.isEmptyOrSpaces(ncModuleName)) {//nc模块
            val modulePath = exportPath + PATH_REPLACEMENT + PATH_MODULES + File.separator + ncModuleName +
                    File.separator
            when (resolved.tier) {
                "client" -> {
                    val isCloudWebClass = (javaName.contains(File.separator + "nccloud") ||
                        javaName.contains(File.separator + "fbip")) &&
                        (packType == WebAppPackType.NCCLOUD || packType == WebAppPackType.FBIP)
                    if (isCloudWebClass) {
                        exportPath + PATH_REPLACEMENT + PATH_HOTWEBS + webServerName + PATH_WEB_INF + PATH_CLASSES
                    } else {
                        modulePath + PATH_CLIENT + PATH_CLASSES
                    }
                }
                "public" -> {
                    cloudFlag = false //这个参数决定了installpatcher文件中有没有copy标签。
                    // 经验证，只有client补丁的时候，没有copy标签。所以这里判断只要进来public和private，就认为不是云原声
                    modulePath + PATH_CLASSES
                }
                "private" -> {
                    cloudFlag = false //这个参数决定了installpatcher文件中有没有copy标签。
                    // 经验证，只有client补丁的时候，没有copy标签。所以这里判断只要进来public和private，就认为不是云原声
                    modulePath + PATH_META_INF + PATH_CLASSES
                }
                else -> {
                    val isCloudWebClass = (javaName.contains(File.separator + "nccloud") ||
                        javaName.contains(File.separator + "fbip")) &&
                        (packType == WebAppPackType.NCCLOUD || packType == WebAppPackType.FBIP)
                    if (isCloudWebClass) {
                        exportPath + PATH_REPLACEMENT + PATH_HOTWEBS + webServerName + PATH_WEB_INF + PATH_CLASSES
                    } else {
                        cloudFlag = false
                        modulePath + PATH_CLASSES
                    }
                }
            }
        } else if (packType == WebAppPackType.NCCHR) {
            //hr补丁，支持云管家
            exportPath + PATH_REPLACEMENT + PATH_HOTWEBS + webServerName + PATH_WEB_INF + PATH_CLASSES
        } else { //普通web项目
            exportPath + webServerName + PATH_WEB_INF + PATH_CLASSES
        }
        val compiled = File(compilerOutputUrl + className)
        if (!compiled.isFile || fromFile.lastModified() > compiled.lastModified()) {
            previewRows?.let {
                val target = Path.of(exportPath).relativize(Path.of(toPath + className).normalize())
                it.add(PreviewRow(fromFile.toPath(), target.toString(), if (compiled.isFile) "编译产物过期" else "缺少编译产物"))
                return null
            }
            throw BusinessException(
                className.substring(1).replace(File.separator, ".") + " is old, please rebuild : " + moduleName
            )
        }
        //输出补丁
        outPatcher(moduleName, compilerOutputUrl + className, toPath + className)
        //导出源文件
        if (srcFlag) {
            outPatcher(moduleName, fromFile.path, toPath + javaName)
        }
        return javaName.substring(1).replace(File.separator, ".")
    }

    /**
     * 递归路径获取可导出的文件
     *
     * @param elementPath elementPath
     * @param fileUrlSet  fileUrlSet
     */
    private fun getFileUrl(elementPath: String, fileUrlSet: MutableSet<String>, module: ModuleSnapshot) {
        com.intellij.openapi.progress.ProgressManager.checkCanceled()
        val file = File(elementPath)
        if (!file.exists()) {
            return
        }
        val normPath = file.toPath().toAbsolutePath().normalize()
        if (file.isDirectory) {
            if (shouldSkipDirectoryInPatchScan(
                    dir = normPath,
                    prodSourceRoots = module.prodSourceRoots,
                    testSourceRoots = module.testSourceRoots,
                    contentRoots = module.contentRoots,
                    prodOutputDir = module.prodOutputDir,
                    testOutputDir = module.testOutputDir
                )
            ) {
                return
            }
            val childrenFile = file.listFiles()
            if (childrenFile != null) {
                for (childFile in childrenFile) {
                    getFileUrl(childFile.path, fileUrlSet, module)
                }
            }
            return
        }

        val inStandardPatchTree = elementPath.contains(PATH_SRC) ||
            elementPath.contains(PATH_META_INF) ||
            elementPath.contains(PATH_METADATA) ||
            elementPath.contains(PATH_RESOURCES) ||
            (elementPath.contains(PATH_HOTWEBS) && elementPath.contains(PATH_OPENAPI))
        val inIdeaSourceOrResourceRoot = module.prodSourceRoots.any { normPath.startsWith(it) }
        if (!inStandardPatchTree && !inIdeaSourceOrResourceRoot) {
            return
        }

        if ((elementPath.endsWith(TYPE_JAVA) && (elementPath.contains(PATH_SRC) || inIdeaSourceOrResourceRoot)) ||
            elementPath.endsWith(TYPE_XML) || elementPath.endsWith(TYPE_UPM) ||
            elementPath.endsWith(TYPE_BMF) || elementPath.endsWith(TYPE_BPF) ||
            elementPath.endsWith(TYPE_PROPERTIES) || elementPath.endsWith(TYPE_REST) ||
            isOpenApiMarkdown(elementPath)
        ) {
            fileUrlSet.add(elementPath)
        }
    }

    /**
     * 输出补丁
     *
     * @param moduleName moduleName
     * @param srcPath    srcPath
     * @param toPath     toPath
     */
    @Throws(Exception::class)
    private fun outPatcher(moduleName: String, srcPath: String, toPath: String) {
        val from = File(srcPath)
        if (!from.exists()) {
            throw BusinessException("please build : $moduleName")
        }
        val exportRoot = Path.of(exportPath).toAbsolutePath().normalize()
        val normalizedTarget = Path.of(toPath).toAbsolutePath().normalize()
        if (!normalizedTarget.startsWith(exportRoot)) {
            throw BusinessException("导出目标超出暂存目录: $normalizedTarget")
        }
        copySinglePatchArtifactCheckingConflict(from, normalizedTarget)
        exportedFiles++
        if (from.name.endsWith(TYPE_CLASS)) {
            // 内部类编译后会成为“类名$*.class”。
            val fileName = from.name.substring(0, from.name.length - TYPE_CLASS.length)
            val siblings = from.parentFile.listFiles()
            if (siblings != null) {
                for (sibling in siblings) {
                    if (sibling.name.startsWith(fileName + "$") && sibling.name.endsWith(TYPE_CLASS)) {
                        val siblingTarget = normalizedTarget.parent.resolve(sibling.name).normalize()
                        copySinglePatchArtifactCheckingConflict(sibling, siblingTarget)
                    }
                }
            }
        }
    }

    @Throws(BusinessException::class)
    private fun copySinglePatchArtifactCheckingConflict(from: File, normalizedTarget: Path) {
        val normSource = from.toPath().toAbsolutePath().normalize()
        val existingSource = exportedTargetOrigins[normalizedTarget]
        previewRows?.let {
            val target = Path.of(exportPath).relativize(normalizedTarget).toString()
            val problem = if (existingSource != null && existingSource != normSource) "目标冲突：$existingSource" else null
            if (existingSource != normSource) it.add(PreviewRow(normSource, target, problem))
            exportedTargetOrigins.putIfAbsent(normalizedTarget, normSource)
            return
        }
        if (existingSource != null && existingSource != normSource) {
            throw BusinessException(
                "补丁文件目标路径冲突：两个不同源文件映射到同一补丁位置 [$normalizedTarget] -> [$existingSource] vs [$normSource]"
            )
        }
        exportedTargetOrigins[normalizedTarget] = normSource
        FileUtil.copy(from, normalizedTarget.toFile())
    }

    /**
     * 获取选中目录下所有可导出目录
     *
     * @param path   path
     * @param module module
     * @return List<String>
     */
    private fun getAllFileList(path: String, module: ModuleSnapshot): List<String> {
        var fileList: MutableList<String> = ArrayList()
        val moduleFile = File(path + PATH_META_INF + File.separator + FILE_MODULE)
        //如果是模块，就向下寻找组件
        if (moduleFile.exists()) {
            val componentFiles = File(path).listFiles()
            if (componentFiles != null) {
                for (component in componentFiles) {
                    if (component.isFile) {
                        continue
                    }
                    val componentFile = File(component.path + File.separator + FILE_COMPONENT)
                    if (componentFile.exists()) {
                        fileList.addAll(getComponentPathList(component))
                    }
                }
            }
        }
        if (fileList.isNotEmpty()) {
            return fileList
        }
        //如果不是模块，则判断是不是组件
        val componentFile = File(path + File.separator + FILE_COMPONENT)
        if (componentFile.exists()) {
            fileList = getComponentPathList(File(path))
        }
        if (fileList.isNotEmpty()) {
            return fileList
        }
        //如果什么都不是，则判断是不是模块下的文件或者目录
        val normSelected = Path.of(path).toAbsolutePath().normalize()
        val inAnyContentRoot = module.contentRoots.any { root -> normSelected.startsWith(root) }
        val primaryRoot = module.primaryContentRoot
        if (inAnyContentRoot || (primaryRoot != null && normSelected.startsWith(primaryRoot))) {
            fileList.add(path)
        }
        return fileList
    }

    /**
     * 获取组件下边可导出的目录
     *
     * @param componentFile componentFile
     * @return List<String>
     */
    private fun getComponentPathList(componentFile: File): MutableList<String> {
        val fileList: MutableList<String> = ArrayList()
        if (componentFile.exists()) {
            for (file in Objects.requireNonNull(componentFile.listFiles())) {
                if (file.isFile) {
                    continue
                }
                if (file.path.endsWith(PATH_META_INF) || file.path.endsWith(PATH_METADATA) ||
                    file.path.endsWith(PATH_RESOURCES) || file.path.endsWith(PATH_SRC) ||
                    file.path.endsWith(PATH_HOTWEBS)
                ) {
                    fileList.add(file.path)
                }
            }
        }
        return fileList
    }

    @Throws(BusinessException::class)
    private fun requireNcModuleName(ncModuleName: String?, file: File) {
        if (StringUtil.isEmptyOrSpaces(ncModuleName)) {
            throw BusinessException("无法确定文件所属 NC 模块: $file")
        }
    }

    companion object {

        private val LOG = Logger.getInstance(ExportPatcherUtil::class.java)

        /**
         * 路径常量
         **/
        private val PATH_CLIENT = File.separator + "client"
        private val PATH_PUBLIC = File.separator + "public"
        private val PATH_PRIVATE = File.separator + "private"
        private val PATH_WEB_INF = File.separator + "WEB-INF"
        private val PATH_CLASSES = File.separator + "classes"
        private val PATH_MAPPER = File.separator + "mapper"
        private val PATH_MODULES = File.separator + "modules"
        private val PATH_META_INF = File.separator + "META-INF"
        private val PATH_METADATA = File.separator + "METADATA"
        private val PATH_RESOURCES = File.separator + "resources"
        private val PATH_MAIN = File.separator + "main"
        private val PATH_EXTEND = File.separator + "extend"
        private val PATH_SRC = File.separator + "src"
        private const val TYPE_JAVA = ".java"
        private const val TYPE_CLASS = ".class"
        private const val TYPE_XML = ".xml"
        private const val TYPE_UPM = ".upm"
        private const val FILE_MODULE = "module.xml"
        private const val NAME_MODULE = "name"
        private val PATH_HOTWEBS = File.separator + "hotwebs"
        private val PATH_REPLACEMENT = File.separator + "replacement"
        private const val TYPE_BMF = ".bmf"
        private const val TYPE_BPF = ".bpf"
        private const val TYPE_PROPERTIES = ".properties"
        private const val FILE_COMPONENT = "component.xml"
        private const val TYPE_REST = ".rest"
        private const val TYPE_OPENAPI_MD = ".md"
        private val PATH_OPENAPI = File.separator + "openapi"
        private val IGNORED_BUILD_OUTPUT_DIR_NAMES = setOf("target", "out", "build", "classes")
        private val ALWAYS_IGNORED_VCS_DIRS = setOf(".git", ".svn", ".hg", ".idea")

        /**
         * Shared directory filter used by both incremental compilation collection ([PatcherDialog]) and
         * patch packaging ([ExportPatcherUtil]).
         *
         * Key rule (P1-09): Workspace-level directory ignore lists (which contain names like `sql`, `docs`, `scripts`,
         * `build`) ONLY apply OUTSIDE production source/resource roots. Once traversal enters a production source or
         * resource root (e.g. `src/main/java/example/sql`), legitimate Java packages named `sql`, `docs`, `scripts`,
         * etc. are NEVER skipped — only real compiler output dirs, test source roots, and VCS hidden dirs are excluded.
         */
        @JvmStatic
        internal fun shouldSkipDirectoryInPatchScan(
            dir: Path,
            prodSourceRoots: Collection<Path>,
            testSourceRoots: Collection<Path>,
            contentRoots: Collection<Path>,
            prodOutputDir: Path? = null,
            testOutputDir: Path? = null
        ): Boolean {
            val normDir = dir.toAbsolutePath().normalize()
            val dirName = normDir.fileName?.toString().orEmpty()
            if (dirName in ALWAYS_IGNORED_VCS_DIRS) {
                return true
            }
            if ((prodOutputDir != null && normDir == prodOutputDir) ||
                (testOutputDir != null && normDir == testOutputDir)
            ) {
                return true
            }
            if (testSourceRoots.any { normDir.startsWith(it) }) {
                return true
            }
            val enclosingContent = contentRoots
                .filter { normDir.startsWith(it) }
                .maxByOrNull { it.nameCount }
            val relFromContent = enclosingContent?.relativize(normDir)?.toString()?.replace('\\', '/')
            if (relFromContent != null && isTestRelativePath(relFromContent)) {
                return true
            }

            // Inside a configured production source/resource root OR inside a standard production tree (src/, META-INF/, etc.):
            // NEVER filter by workspace folder names like `sql`, `docs`, `scripts`, `build`, `dist`!
            if (isInsideProductionSourceTree(normDir, prodSourceRoots, relFromContent)) {
                return false
            }

            return dirName in YonDevToolsPaths.IGNORED_WORKSPACE_DIRS ||
                dirName in IGNORED_BUILD_OUTPUT_DIR_NAMES
        }

        private fun isInsideProductionSourceTree(
            normDir: Path,
            prodSourceRoots: Collection<Path>,
            relFromContent: String?
        ): Boolean {
            if (prodSourceRoots.any { normDir.startsWith(it) }) {
                return true
            }
            if (!relFromContent.isNullOrEmpty()) {
                val segs = relFromContent.split('/').filter { it.isNotEmpty() }
                if (segs.any { it == "src" || it == "META-INF" || it == "METADATA" || it == "resources" || it == "hotwebs" }) {
                    return true
                }
            } else {
                val normSlash = normDir.toString().replace('\\', '/')
                if (normSlash.contains("/src/") || normSlash.endsWith("/src")) {
                    return true
                }
            }
            return false
        }

        @JvmStatic
        internal fun isTestRelativePath(relSlash: String): Boolean {
            val clean = relSlash.trimStart('/')
            return clean == "test" ||
                clean.startsWith("test/") ||
                clean == "src/test" ||
                clean.startsWith("src/test/") ||
                clean.contains("/src/test/") ||
                clean.endsWith("/src/test")
        }

        @JvmStatic
        fun inferWebAppPackType(rawAppName: String?): WebAppPackType {
            val lower = rawAppName?.trim()?.lowercase().orEmpty()
            return when {
                lower.startsWith("nccloud") -> WebAppPackType.NCCLOUD
                lower.startsWith("fbip") -> WebAppPackType.FBIP
                lower.startsWith("ncchr") -> WebAppPackType.NCCHR
                else -> WebAppPackType.GENERIC_WEB
            }
        }

        private val FILE_NAME_PART_PATTERN = Regex("[\\p{L}\\p{N}._-]+")

        @JvmStatic
        @Throws(BusinessException::class)
        fun validateFileNamePart(value: String?, fieldName: String) {
            if (value == null || StringUtil.isEmptyOrSpaces(value) || !value.matches(FILE_NAME_PART_PATTERN) ||
                "." == value || ".." == value
            ) {
                throw BusinessException("$fieldName can only contain letters, numbers, '.', '_' and '-'")
            }
        }

        @JvmStatic
        fun isOpenApiMarkdown(path: String?): Boolean {
            if (path == null || !path.endsWith(".md")) {
                return false
            }
            val normalized = path.replace('\\', '/')
            return normalized.contains("/openapi/")
        }

        /**
         * 按 Java `String.split(regex)` 语义拆分（丢弃末尾空串），保证与原有路径截取逻辑一致。
         */
        private fun javaSplit(input: String, regex: String): Array<String> =
            Pattern.compile(regex).split(input)

        /**
         * 将多行描述转换为 markdown 列表（每行前加 "- "），按 Java `String.split` 语义丢弃末尾空行。
         */
        private fun toMarkdownList(text: String): String =
            javaSplit(text, "\n").joinToString("\n") { lineStr -> "- $lineStr" }
    }
}
