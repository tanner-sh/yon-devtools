package com.tanner.base

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * Strictly read-only inspector for UAP / NC65 / NCC / FBIP Home directories.
 * Never creates, modifies, moves, or deletes any file inside the inspected Home.
 */
object UapHomeProfileDetector {

    private const val CONFIG_FILE_LOADER_ENTRY = "org/apache/tomcat/util/file/ConfigFileLoader.class"
    private const val PARALLEL_LOADER_ENTRY = "org/apache/catalina/loader/ParallelWebappClassLoader.class"
    private const val FBIP_BOOT_APP_CLASS = "WEB-INF/classes/nccloud/FBIPApplication.class"
    private const val RESOURCE_INITOR_CLASS_REL = "nccloud/framework/core/config/ResourceInitor.class"

    private val KNOWN_PRIMARY_APPS = setOf("nccloud", "fbip", "ncchr")

    enum class ContainerKind(val displayName: String) {
        CLASSIC_TOMCAT85("Tomcat 8.5"),
        CLASSIC_TOMCAT9("Tomcat 9"),
        CLASSIC_TOMCAT7("Tomcat 7 (NC65)"),
        FBIP_SPRING_BOOT("FBIP 8.2 Spring Boot"),
        UNKNOWN("未知容器")
    }

    enum class MigrationState(val displayName: String) {
        UNMIGRATED("原生未迁移"),
        MIGRATED("已迁移态"),
        MIXED("混合态"),
        NOT_APPLICABLE("独立架构")
    }

    data class WebAppInfo(
        val name: String,
        val rootDir: Path,
        val webInfDir: Path,
        val hasWebXml: Boolean,
        val libJarCount: Int,
        val classesFileCount: Int,
        val extendFileCount: Int,
        val isPrimaryCandidate: Boolean
    )

    data class ResourceInitorInfo(
        val targetAppName: String,
        val sourceLocation: String
    )

    data class JarConflictSummary(
        val sameNameJarCount: Int,
        val differingJarCount: Int,
        val sampleNames: List<String>
    ) {
        fun hasConflicts(): Boolean = differingJarCount > 0
    }

    data class UapHomeProfile(
        val homeDir: Path,
        val effectiveAppRoot: Path,
        val containerKind: ContainerKind,
        val supportsZeroMutationHook: Boolean,
        val webApps: List<WebAppInfo>,
        val primaryWebApps: List<WebAppInfo>,
        val defaultActiveWebApp: String,
        val migrationState: MigrationState
    ) {
        fun isSpringBootLayout(): Boolean = containerKind == ContainerKind.FBIP_SPRING_BOOT

        fun resolveActiveWebApp(configuredApp: String?): WebAppInfo? {
            if (isSpringBootLayout() || webApps.isEmpty()) {
                return null
            }
            val normalized = configuredApp?.trim().orEmpty()
            if (normalized.isNotEmpty()) {
                webApps.firstOrNull { it.name == normalized }?.let { return it }
            }
            if (defaultActiveWebApp.isNotEmpty()) {
                webApps.firstOrNull { it.name == defaultActiveWebApp }?.let { return it }
            }
            return primaryWebApps.firstOrNull()
        }

        fun resolveActiveWebAppName(configuredApp: String?): String {
            return resolveActiveWebApp(configuredApp)?.name.orEmpty()
        }

        fun resolveExtendDir(configuredApp: String?): Path? {
            if (isSpringBootLayout()) {
                return effectiveAppRoot.resolve("WEB-INF").resolve("extend")
            }
            val app = resolveActiveWebApp(configuredApp)
            if (app != null) {
                return app.webInfDir.resolve("extend")
            }
            val fallbackName = configuredApp?.trim()?.takeIf { it.isNotEmpty() } ?: "nccloud"
            return homeDir.resolve("hotwebs").resolve(fallbackName).resolve("WEB-INF").resolve("extend")
        }

        /**
         * Strict write-target resolver: only auto-selects when [configuredApp] is blank.
         * If an explicit [configuredApp] is specified but absent from `hotwebs/`, aborts instead of
         * silently falling back to another web application.
         */
        @Throws(BusinessException::class)
        fun resolveExtendDirStrictly(configuredApp: String?): Path {
            if (isSpringBootLayout()) {
                return effectiveAppRoot.resolve("WEB-INF").resolve("extend")
            }
            val explicit = configuredApp?.trim().orEmpty()
            if (explicit.isNotEmpty()) {
                webApps.firstOrNull { it.name == explicit }?.let {
                    return it.webInfDir.resolve("extend")
                }
                if (webApps.isNotEmpty()) {
                    val available = webApps.joinToString(", ") { it.name }
                    throw BusinessException(
                        "目标 Web 应用「$explicit」在 NC Home 的 hotwebs 目录中不存在（可选应用：$available），已中止写入以避免误改其他应用"
                    )
                }
                return homeDir.resolve("hotwebs").resolve(explicit).resolve("WEB-INF").resolve("extend")
            }
            val auto = resolveActiveWebApp(null)
            if (auto != null) {
                return auto.webInfDir.resolve("extend")
            }
            return homeDir.resolve("hotwebs").resolve("nccloud").resolve("WEB-INF").resolve("extend")
        }

        fun resolveWebInfLibDir(configuredApp: String?): Path? {
            if (isSpringBootLayout()) {
                return effectiveAppRoot.resolve("WEB-INF").resolve("lib")
            }
            return resolveActiveWebApp(configuredApp)?.webInfDir?.resolve("lib")
        }

        fun resolveWebInfClassesDir(configuredApp: String?): Path? {
            if (isSpringBootLayout()) {
                return effectiveAppRoot.resolve("WEB-INF").resolve("classes")
            }
            return resolveActiveWebApp(configuredApp)?.webInfDir?.resolve("classes")
        }

        fun detectResourceInitorTarget(configuredApp: String? = null): ResourceInitorInfo? {
            if (isSpringBootLayout() || containerKind == ContainerKind.CLASSIC_TOMCAT7) {
                return null
            }
            val activeName = resolveActiveWebAppName(configuredApp).ifEmpty { null }
            return detectResourceInitorTargetApp(homeDir, activeName)
        }

        fun detectJarConflicts(configuredApp: String? = null): JarConflictSummary {
            if (isSpringBootLayout() || containerKind == ContainerKind.CLASSIC_TOMCAT7) {
                return JarConflictSummary(0, 0, emptyList())
            }
            val activeName = resolveActiveWebAppName(configuredApp)
            if (activeName.isEmpty()) {
                return JarConflictSummary(0, 0, emptyList())
            }
            return detectWebInfExternalJarConflicts(homeDir, activeName)
        }

        fun summaryText(configuredApp: String? = null): String {
            val parts = ArrayList<String>(5)
            parts.add(containerKind.displayName)
            if (isSpringBootLayout()) {
                parts.add("入口: nccloud.FBIPApplication")
            } else {
                val active = resolveActiveWebApp(configuredApp)
                if (active != null) {
                    parts.add("应用: ${active.name}")
                    if (!active.hasWebXml) {
                        parts.add("缺少 WEB-INF/web.xml")
                    }
                }
                if (migrationState != MigrationState.NOT_APPLICABLE) {
                    parts.add(migrationState.displayName)
                }
                if (supportsZeroMutationHook) {
                    parts.add("支持零侵入调试")
                } else if (containerKind == ContainerKind.CLASSIC_TOMCAT7) {
                    parts.add("经典直启兼容")
                }
            }
            return parts.joinToString("  |  ")
        }
    }

    @JvmStatic
    fun detect(homePath: String?): UapHomeProfile? {
        if (homePath.isNullOrBlank()) {
            return null
        }
        return detect(Path.of(homePath.trim()))
    }

    @JvmStatic
    fun detect(homeDir: Path): UapHomeProfile {
        val normHome = homeDir.toAbsolutePath().normalize()
        if (!Files.isDirectory(normHome)) {
            return UapHomeProfile(
                homeDir = normHome,
                effectiveAppRoot = normHome,
                containerKind = ContainerKind.UNKNOWN,
                supportsZeroMutationHook = false,
                webApps = emptyList(),
                primaryWebApps = emptyList(),
                defaultActiveWebApp = "",
                migrationState = MigrationState.NOT_APPLICABLE
            )
        }

        val middlewareDir = normHome.resolve("middleware")
        if (!Files.isDirectory(middlewareDir)) {
            val springBootRoot = detectSpringBootRoot(normHome)
            if (springBootRoot != null) {
                return UapHomeProfile(
                    homeDir = normHome,
                    effectiveAppRoot = springBootRoot,
                    containerKind = ContainerKind.FBIP_SPRING_BOOT,
                    supportsZeroMutationHook = false,
                    webApps = emptyList(),
                    primaryWebApps = emptyList(),
                    defaultActiveWebApp = "",
                    migrationState = MigrationState.NOT_APPLICABLE
                )
            }
        }

        val containerKind = detectClassicContainer(middlewareDir)
        val supportsHook = containerKind == ContainerKind.CLASSIC_TOMCAT85 ||
            containerKind == ContainerKind.CLASSIC_TOMCAT9

        val webApps = scanHotwebs(normHome.resolve("hotwebs"))
        val primaryWebApps = webApps.filter { it.isPrimaryCandidate }
        val defaultApp = chooseDefaultWebApp(normHome, primaryWebApps, webApps)
        val activeInfo = webApps.firstOrNull { it.name == defaultApp }
        val migrationState = detectMigrationState(normHome, containerKind, activeInfo)

        return UapHomeProfile(
            homeDir = normHome,
            effectiveAppRoot = normHome,
            containerKind = containerKind,
            supportsZeroMutationHook = supportsHook,
            webApps = webApps,
            primaryWebApps = primaryWebApps,
            defaultActiveWebApp = defaultApp,
            migrationState = migrationState
        )
    }

    /**
     * Reads the effective `nccloud.framework.core.config.ResourceInitor.class` bytes in exact runtime
     * classloader precedence order (strictly read-only, never loads or executes target bytecode) and
     * extracts the hardcoded `hotwebs/<app>/WEB-INF` directory name scanned by `getJarFiles()` / `loadExtendFiles()`.
     */
    @JvmStatic
    fun detectResourceInitorTargetApp(homeDir: Path, activeWebApp: String?): ResourceInitorInfo? {
        val normHome = homeDir.toAbsolutePath().normalize()
        val classBytesWithSource = findEffectiveResourceInitorBytes(normHome, activeWebApp) ?: return null
        val parsedApp = parseResourceInitorHotwebName(classBytesWithSource.first) ?: return null
        return ResourceInitorInfo(targetAppName = parsedApp, sourceLocation = classBytesWithSource.second)
    }

    /**
     * Strictly read-only comparison of JARs sharing the same filename between
     * `hotwebs/<activeWebApp>/WEB-INF/lib` and `external/lib`.
     */
    @JvmStatic
    fun detectWebInfExternalJarConflicts(homeDir: Path, activeWebApp: String): JarConflictSummary {
        val normHome = homeDir.toAbsolutePath().normalize()
        val webLibDir = normHome.resolve("hotwebs").resolve(activeWebApp).resolve("WEB-INF").resolve("lib")
        val extLibDir = normHome.resolve("external").resolve("lib")
        if (!Files.isDirectory(webLibDir) || !Files.isDirectory(extLibDir)) {
            return JarConflictSummary(0, 0, emptyList())
        }
        val webJars = listRegularJarsByName(webLibDir)
        if (webJars.isEmpty()) {
            return JarConflictSummary(0, 0, emptyList())
        }
        val extJars = listRegularJarsByName(extLibDir)
        if (extJars.isEmpty()) {
            return JarConflictSummary(0, 0, emptyList())
        }

        var sameName = 0
        var differing = 0
        val samples = ArrayList<String>(5)
        for ((name, webPath) in webJars) {
            val extPath = extJars[name] ?: continue
            sameName++
            val isDifferent = try {
                Files.size(webPath) != Files.size(extPath) ||
                    !sha256Equals(webPath, extPath)
            } catch (_: Exception) {
                true
            }
            if (isDifferent) {
                differing++
                if (samples.size < 5) {
                    samples.add(name)
                }
            }
        }
        return JarConflictSummary(sameName, differing, samples)
    }

    private fun findEffectiveResourceInitorBytes(normHome: Path, activeWebApp: String?): Pair<ByteArray, String>? {
        val app = activeWebApp?.trim().orEmpty()
        // 1. hotwebs/<activeApp>/WEB-INF/classes
        if (app.isNotEmpty()) {
            val appClass = normHome.resolve("hotwebs").resolve(app)
                .resolve("WEB-INF").resolve("classes").resolve(RESOURCE_INITOR_CLASS_REL)
            if (Files.isRegularFile(appClass)) {
                runCatching { Files.readAllBytes(appClass) }.getOrNull()
                    ?.let { return it to "hotwebs/$app/WEB-INF/classes" }
            }
        }
        // 2. external/classes (e.g., fbip_v81_home official ResourceInitor.class override)
        val extClass = normHome.resolve("external").resolve("classes").resolve(RESOURCE_INITOR_CLASS_REL)
        if (Files.isRegularFile(extClass)) {
            runCatching { Files.readAllBytes(extClass) }.getOrNull()
                ?.let { return it to "external/classes" }
        }
        // 3. hotwebs/<activeApp>/WEB-INF/lib/*.jar
        if (app.isNotEmpty()) {
            val appLibDir = normHome.resolve("hotwebs").resolve(app).resolve("WEB-INF").resolve("lib")
            findClassEntryInJarDir(appLibDir, RESOURCE_INITOR_CLASS_REL)?.let { (bytes, jarName) ->
                return bytes to "hotwebs/$app/WEB-INF/lib/$jarName"
            }
        }
        // 4. external/lib/*.jar
        val extLibDir = normHome.resolve("external").resolve("lib")
        findClassEntryInJarDir(extLibDir, RESOURCE_INITOR_CLASS_REL)?.let { (bytes, jarName) ->
            return bytes to "external/lib/$jarName"
        }
        return null
    }

    private fun findClassEntryInJarDir(dir: Path, entryName: String): Pair<ByteArray, String>? {
        if (!Files.isDirectory(dir)) {
            return null
        }
        val jars = try {
            Files.list(dir).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".jar") }
                    .sorted(compareBy<Path> {
                        val n = it.fileName.toString().lowercase()
                        when {
                            n.startsWith("pubplatform_baselevel") -> 0
                            n.contains("platform") -> 1
                            else -> 2
                        }
                    }.thenBy { it.fileName.toString() })
                    .toList()
            }
        } catch (_: Exception) {
            return null
        }
        for (jar in jars) {
            try {
                ZipFile(jar.toFile()).use { zip ->
                    val entry = zip.getEntry(entryName) ?: return@use
                    zip.getInputStream(entry).use { input ->
                        return input.readBytes() to jar.fileName.toString()
                    }
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    /**
     * Parses a Java classfile's constant pool and `getJarFiles` / `loadExtendFiles` / `getUploadwhitelistFile`
     * method `Code` bytecodes to extract the exact string literal pushed between `"hotwebs"` and `"WEB-INF"`.
     */
    @JvmStatic
    fun parseResourceInitorHotwebName(classBytes: ByteArray): String? {
        return try {
            val dis = DataInputStream(ByteArrayInputStream(classBytes))
            val magic = dis.readInt()
            if (magic != 0xCAFEBABE.toInt()) return null
            dis.readUnsignedShort() // minor
            dis.readUnsignedShort() // major
            val cpCount = dis.readUnsignedShort()
            val utf8Pool = arrayOfNulls<String>(cpCount)
            val stringRefPool = IntArray(cpCount) { -1 }

            var idx = 1
            while (idx < cpCount) {
                when (val tag = dis.readUnsignedByte()) {
                    1 -> utf8Pool[idx] = dis.readUTF() // CONSTANT_Utf8
                    3, 4 -> dis.skipBytes(4) // Integer, Float
                    5, 6 -> { // Long, Double occupy 2 slots
                        dis.skipBytes(8)
                        idx++
                    }
                    7 -> dis.skipBytes(2) // Class
                    8 -> stringRefPool[idx] = dis.readUnsignedShort() // String -> utf8 index
                    9, 10, 11, 12, 17, 18 -> dis.skipBytes(4) // Fieldref, Methodref, InterfaceMethodref, NameAndType, Dynamic, InvokeDynamic
                    15 -> dis.skipBytes(3) // MethodHandle
                    16, 19, 20 -> dis.skipBytes(2) // MethodType, Module, Package
                    else -> return null
                }
                idx++
            }

            fun resolveString(cpIdx: Int): String? {
                if (cpIdx <= 0 || cpIdx >= cpCount) return null
                val utfIdx = stringRefPool[cpIdx]
                return if (utfIdx in 1 until cpCount) utf8Pool[utfIdx] else null
            }

            dis.skipBytes(6) // access_flags, this_class, super_class
            val interfacesCount = dis.readUnsignedShort()
            dis.skipBytes(interfacesCount * 2)

            // Skip fields
            val fieldsCount = dis.readUnsignedShort()
            repeat(fieldsCount) {
                dis.skipBytes(6) // access, name, descriptor
                val attrCount = dis.readUnsignedShort()
                repeat(attrCount) {
                    dis.skipBytes(2)
                    val attrLen = dis.readInt()
                    dis.skipBytes(attrLen)
                }
            }

            // Inspect methods: getJarFiles, loadExtendFiles, getUploadwhitelistFile
            val targetMethods = setOf("getJarFiles", "loadExtendFiles", "getUploadwhitelistFile")
            val methodsCount = dis.readUnsignedShort()
            repeat(methodsCount) {
                dis.skipBytes(2) // access_flags
                val nameIdx = dis.readUnsignedShort()
                dis.skipBytes(2) // descriptor_index
                val methodName = if (nameIdx in 1 until cpCount) utf8Pool[nameIdx] else null
                val attrCount = dis.readUnsignedShort()
                repeat(attrCount) {
                    val attrNameIdx = dis.readUnsignedShort()
                    val attrLen = dis.readInt()
                    val attrName = if (attrNameIdx in 1 until cpCount) utf8Pool[attrNameIdx] else null
                    if (methodName in targetMethods && attrName == "Code" && attrLen >= 8) {
                        val attrBytes = ByteArray(attrLen)
                        dis.readFully(attrBytes)
                        extractHotwebAppFromCodeAttribute(attrBytes, ::resolveString)?.let { return it }
                    } else {
                        dis.skipBytes(attrLen)
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun extractHotwebAppFromCodeAttribute(
        codeAttrBytes: ByteArray,
        resolveString: (Int) -> String?
    ): String? {
        val dis = DataInputStream(ByteArrayInputStream(codeAttrBytes))
        dis.skipBytes(4) // max_stack, max_locals
        val codeLen = dis.readInt()
        if (codeLen <= 0 || codeLen > codeAttrBytes.size - 8) return null
        val code = ByteArray(codeLen)
        dis.readFully(code)

        // Collect all string constants pushed by ldc (0x12) and ldc_w (0x13) in bytecode order
        val pushedStrings = ArrayList<String>()
        var pc = 0
        while (pc < code.size) {
            val op = code[pc].toInt() and 0xFF
            when (op) {
                0x12 -> { // ldc u1
                    if (pc + 1 < code.size) {
                        val cpIdx = code[pc + 1].toInt() and 0xFF
                        resolveString(cpIdx)?.let { pushedStrings.add(it) }
                    }
                    pc += 2
                }
                0x13 -> { // ldc_w u2
                    if (pc + 2 < code.size) {
                        val cpIdx = ((code[pc + 1].toInt() and 0xFF) shl 8) or (code[pc + 2].toInt() and 0xFF)
                        resolveString(cpIdx)?.let { pushedStrings.add(it) }
                    }
                    pc += 3
                }
                else -> pc += instructionLength(code, pc, op)
            }
        }

        // Look for the exact sequence: "hotwebs", <appName>, "WEB-INF"
        for (i in 0 until pushedStrings.size - 2) {
            if (pushedStrings[i] == "hotwebs" && pushedStrings[i + 2] == "WEB-INF") {
                val candidate = pushedStrings[i + 1].trim()
                if (candidate.isNotEmpty() && candidate != "WEB-INF") {
                    return candidate
                }
            }
        }
        return null
    }

    private fun instructionLength(code: ByteArray, pc: Int, op: Int): Int {
        return when (op) {
            // 1-byte operand
            0x10, 0x15, 0x16, 0x17, 0x18, 0x19, 0x36, 0x37, 0x38, 0x39, 0x3A, 0xA9, 0xBC -> 2
            // 2-byte operand
            0x11, 0x14, 0x84, 0x99, 0x9A, 0x9B, 0x9C, 0x9D, 0x9E, 0x9F, 0xA0, 0xA1, 0xA2, 0xA3,
            0xA4, 0xA5, 0xA6, 0xA7, 0xA8, 0xB2, 0xB3, 0xB4, 0xB5, 0xB6, 0xB7, 0xB8, 0xBB, 0xBD,
            0xC0, 0xC1, 0xC6, 0xC7 -> 3
            // 3-byte operand (multianewarray)
            0xC5 -> 4
            // 4-byte operand (invokeinterface, invokedynamic, goto_w, jsr_w)
            0xB9, 0xBA, 0xC8, 0xC9 -> 5
            // wide
            0xC4 -> if (pc + 1 < code.size && (code[pc + 1].toInt() and 0xFF) == 0x84) 6 else 4
            // tableswitch
            0xAA -> {
                val aligned = (pc + 4) and 3.inv()
                if (aligned + 12 > code.size) return code.size - pc
                val low = readIntBE(code, aligned + 4)
                val high = readIntBE(code, aligned + 8)
                val count = (high - low + 1).coerceAtLeast(0)
                (aligned + 12 + count * 4) - pc
            }
            // lookupswitch
            0xAB -> {
                val aligned = (pc + 4) and 3.inv()
                if (aligned + 8 > code.size) return code.size - pc
                val npairs = readIntBE(code, aligned + 4).coerceAtLeast(0)
                (aligned + 8 + npairs * 8) - pc
            }
            else -> 1
        }
    }

    private fun readIntBE(bytes: ByteArray, offset: Int): Int {
        return ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)
    }

    private fun listRegularJarsByName(dir: Path): Map<String, Path> {
        val result = LinkedHashMap<String, Path>()
        try {
            Files.list(dir).use { stream ->
                stream.filter { Files.isRegularFile(it) }
                    .filter {
                        val n = it.fileName.toString()
                        n.endsWith(".jar") && !n.contains("_src")
                    }
                    .sorted()
                    .forEach { result[it.fileName.toString()] = it }
            }
        } catch (_: Exception) {
        }
        return result
    }

    private fun sha256Equals(a: Path, b: Path): Boolean {
        return sha256(a).contentEquals(sha256(b))
    }

    private fun sha256(file: Path): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest()
    }

    private fun detectSpringBootRoot(normHome: Path): Path? {
        if (Files.isRegularFile(normHome.resolve(FBIP_BOOT_APP_CLASS))) {
            return normHome
        }
        val nestedFbip = normHome.resolve("fbip")
        if (Files.isRegularFile(nestedFbip.resolve(FBIP_BOOT_APP_CLASS))) {
            return nestedFbip
        }
        return null
    }

    private fun detectClassicContainer(middlewareDir: Path): ContainerKind {
        if (!Files.isDirectory(middlewareDir)) {
            return ContainerKind.UNKNOWN
        }
        val embedCoreJar = middlewareDir.resolve("tc-tomcat-embed-core.jar")
        if (Files.isRegularFile(embedCoreJar) && hasModernTomcatEntries(embedCoreJar)) {
            return ContainerKind.CLASSIC_TOMCAT9
        }
        val tcsrcJar = middlewareDir.resolve("tcsrc.jar")
        if (Files.isRegularFile(tcsrcJar) && hasModernTomcatEntries(tcsrcJar)) {
            return ContainerKind.CLASSIC_TOMCAT85
        }
        try {
            Files.list(middlewareDir).use { stream ->
                val jars = stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".jar") }
                    .sorted()
                    .toList()
                for (jar in jars) {
                    val name = jar.fileName.toString()
                    if (name == "tcsrc.jar" || name == "tc-tomcat-embed-core.jar") {
                        continue
                    }
                    if (name.startsWith("tc-tomcat") && hasModernTomcatEntries(jar)) {
                        return ContainerKind.CLASSIC_TOMCAT9
                    }
                }
                for (jar in jars) {
                    val name = jar.fileName.toString()
                    if (name == "tomcat.jar" || name == "mw.jar") {
                        return ContainerKind.CLASSIC_TOMCAT7
                    }
                }
            }
        } catch (_: Exception) {
        }
        return ContainerKind.UNKNOWN
    }

    private fun hasModernTomcatEntries(jarPath: Path): Boolean {
        return try {
            ZipFile(jarPath.toFile()).use { zip ->
                zip.getEntry(CONFIG_FILE_LOADER_ENTRY) != null &&
                    zip.getEntry(PARALLEL_LOADER_ENTRY) != null
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun scanHotwebs(hotwebsDir: Path): List<WebAppInfo> {
        if (!Files.isDirectory(hotwebsDir)) {
            return emptyList()
        }
        val result = ArrayList<WebAppInfo>()
        try {
            Files.list(hotwebsDir).use { stream ->
                val dirs = stream.filter { Files.isDirectory(it) }.sorted().toList()
                for (dir in dirs) {
                    val webInf = dir.resolve("WEB-INF")
                    if (!Files.isDirectory(webInf)) {
                        continue
                    }
                    val name = dir.fileName.toString()
                    val webXml = webInf.resolve("web.xml")
                    val hasWebXml = Files.isRegularFile(webXml)
                    val libJarCount = countJars(webInf.resolve("lib"))
                    val classesCount = countRegularFilesShallowOrAny(webInf.resolve("classes"))
                    val extendCount = countRegularFilesShallowOrAny(webInf.resolve("extend"))
                    val isPrimary = isPrimaryCandidate(
                        name = name,
                        webXml = webXml,
                        hasWebXml = hasWebXml,
                        libJarCount = libJarCount,
                        classesFileCount = classesCount,
                        extendCount = extendCount
                    )
                    result.add(
                        WebAppInfo(
                            name = name,
                            rootDir = dir,
                            webInfDir = webInf,
                            hasWebXml = hasWebXml,
                            libJarCount = libJarCount,
                            classesFileCount = classesCount,
                            extendFileCount = extendCount,
                            isPrimaryCandidate = isPrimary
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }
        return result
    }

    private fun isPrimaryCandidate(
        name: String,
        webXml: Path,
        hasWebXml: Boolean,
        libJarCount: Int,
        classesFileCount: Int,
        extendCount: Int
    ): Boolean {
        val lower = name.lowercase()
        val hasAnyContent = hasWebXml || libJarCount > 0 || classesFileCount > 0 || extendCount > 0
        if (lower in KNOWN_PRIMARY_APPS || lower.startsWith("nccloud") || lower.startsWith("fbip")) {
            return hasAnyContent
        }
        if (hasWebXml && (libJarCount > 0 || classesFileCount > 0 || extendCount > 0)) {
            val snippet = readPrefix(webXml, 4096)
            if (snippet.contains("nccloud.")) {
                return true
            }
        }
        return false
    }

    private fun chooseDefaultWebApp(
        normHome: Path,
        primaryApps: List<WebAppInfo>,
        allApps: List<WebAppInfo>
    ): String {
        if (primaryApps.isEmpty()) {
            return ""
        }
        // Prefer the app that the effective ResourceInitor actually scans if present among primary apps
        val initorTarget = detectResourceInitorTargetApp(normHome, null)?.targetAppName
        if (!initorTarget.isNullOrBlank() && primaryApps.any { it.name == initorTarget }) {
            return initorTarget
        }
        val hasFbip = primaryApps.any { it.name == "fbip" }
        val hasNccloud = primaryApps.any { it.name == "nccloud" }
        if (hasFbip && !hasNccloud) {
            return "fbip"
        }
        if (hasNccloud) {
            return "nccloud"
        }
        return primaryApps.firstOrNull { it.hasWebXml }?.name
            ?: primaryApps.firstOrNull()?.name
            ?: allApps.firstOrNull()?.name.orEmpty()
    }

    private fun detectMigrationState(
        normHome: Path,
        containerKind: ContainerKind,
        activeApp: WebAppInfo?
    ): MigrationState {
        if (containerKind == ContainerKind.CLASSIC_TOMCAT7 ||
            containerKind == ContainerKind.FBIP_SPRING_BOOT ||
            activeApp == null
        ) {
            return MigrationState.NOT_APPLICABLE
        }
        val hasWebInfArtifacts = activeApp.libJarCount > 0 || activeApp.classesFileCount > 0
        val hasExtend = activeApp.extendFileCount > 0
        return when {
            hasWebInfArtifacts && hasExtend -> MigrationState.MIXED
            hasWebInfArtifacts -> MigrationState.UNMIGRATED
            hasExtend || countJars(normHome.resolve("external").resolve("lib")) > 0 -> MigrationState.MIGRATED
            else -> MigrationState.UNMIGRATED
        }
    }

    private fun countJars(dir: Path): Int {
        if (!Files.isDirectory(dir)) {
            return 0
        }
        return try {
            Files.list(dir).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".jar") }
                    .count()
                    .toInt()
            }
        } catch (_: Exception) {
            0
        }
    }

    private fun countRegularFilesShallowOrAny(dir: Path): Int {
        if (!Files.isDirectory(dir)) {
            return 0
        }
        return try {
            Files.walk(dir).use { stream ->
                stream.filter { Files.isRegularFile(it) }
                    .limit(1)
                    .count()
                    .toInt()
            }
        } catch (_: Exception) {
            0
        }
    }

    private fun readPrefix(file: Path, maxBytes: Int): String {
        return try {
            Files.newInputStream(file).use { input ->
                val buf = ByteArray(maxBytes)
                val read = input.read(buf)
                if (read <= 0) "" else String(buf, 0, read, Charsets.UTF_8)
            }
        } catch (_: Exception) {
            ""
        }
    }
}
