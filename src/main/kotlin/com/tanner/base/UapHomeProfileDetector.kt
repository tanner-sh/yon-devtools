package com.tanner.base

import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

/**
 * Strictly read-only inspector for UAP / NC65 / NCC / FBIP Home directories.
 * Never creates, modifies, moves, or deletes any file inside the inspected Home.
 */
object UapHomeProfileDetector {

    private const val CONFIG_FILE_LOADER_ENTRY = "org/apache/tomcat/util/file/ConfigFileLoader.class"
    private const val PARALLEL_LOADER_ENTRY = "org/apache/catalina/loader/ParallelWebappClassLoader.class"
    private const val FBIP_BOOT_APP_CLASS = "WEB-INF/classes/nccloud/FBIPApplication.class"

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

        fun summaryText(configuredApp: String? = null): String {
            val parts = ArrayList<String>(4)
            parts.add(containerKind.displayName)
            if (isSpringBootLayout()) {
                parts.add("入口: nccloud.FBIPApplication")
            } else {
                val active = resolveActiveWebApp(configuredApp)
                if (active != null) {
                    parts.add("应用: ${active.name}")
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
        // Check any other jar in middleware/ in case a custom build renamed tc-tomcat-embed-core.jar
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
                    val isPrimary = isPrimaryCandidate(name, webXml, hasWebXml, libJarCount, extendCount)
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
        extendCount: Int
    ): Boolean {
        val lower = name.lowercase()
        if (lower in KNOWN_PRIMARY_APPS || lower.startsWith("nccloud") || lower.startsWith("fbip")) {
            return hasWebXml || libJarCount > 0 || extendCount > 0
        }
        if (hasWebXml && (libJarCount > 0 || extendCount > 0)) {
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
        // Prefer exact "fbip" when fbip exists without nccloud (e.g. fbip_v81_home)
        val hasFbip = primaryApps.any { it.name == "fbip" }
        val hasNccloud = primaryApps.any { it.name == "nccloud" }
        if (hasFbip && !hasNccloud) {
            return "fbip"
        }
        if (hasNccloud) {
            // Check if external/classes overrides ResourceInitor to point to fbip
            val overrideInitor = normHome.resolve("external/classes/nccloud/framework/core/config/ResourceInitor.class")
            if (hasFbip && Files.isRegularFile(overrideInitor)) {
                return "fbip"
            }
            return "nccloud"
        }
        // Prefer an app that actually has web.xml or artifacts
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
