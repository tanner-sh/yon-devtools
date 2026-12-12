package com.tanner.bip.yms

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.concurrency.AppExecutorUtil
import com.tanner.base.BusinessException
import com.tanner.base.YonDevToolsPaths
import com.tanner.bip.client.BipEndpointResolver
import com.tanner.bip.client.BipNetworkUtil
import com.tanner.bip.config.BipCredentialStore
import com.tanner.bip.config.BipProjectSettings
import java.io.File
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * Launches or reuses a project-isolated Google Chrome debug instance and injects the `rdbga`
 * routing cookie (plus reads authenticated session cookies) via Chrome DevTools Protocol (CDP)
 * over pure JDK 21 WebSocket.
 */
object ChromeCdpLauncher {

    const val SESSION_TOKEN_COOKIE_NAME: String = "yht_access_token"
    const val INSTANCE_ARG_PREFIX: String = "--yon-devtools-instance="
    private const val CDP_PORT_START: Int = 9222
    private const val CDP_PORT_END: Int = 9399
    private const val PORT_MARKER_FILE: String = ".cdp-port"
    private val IPV4_LITERAL_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    private val gson = Gson()
    private val activeMarkersByProfile = ConcurrentHashMap<String, DebugInstanceMarker>()
    private val activeWatchdogsByProfile = ConcurrentHashMap<String, ScheduledFuture<*>>()
    private val mirroredCookieKeysByProfile = ConcurrentHashMap<String, Set<Pair<String, String>>>()
    private val lastManagedRdbgaByProfile = ConcurrentHashMap<String, String>()
    private val persistedSessionCookiesByProfile = ConcurrentHashMap<String, String>()

    data class DebugInstanceMarker(
        val port: Int,
        val pid: Long,
        val profileDir: String,
        val instanceId: String,
        val browserWsUrl: String
    )

    private val localHttpClient: HttpClient by lazy {
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build()
    }

    data class CdpPageTarget(
        val id: String,
        val url: String,
        val webSocketDebuggerUrl: String
    )

    data class LaunchOutcome(
        val debugPort: Int,
        val reusedExistingChrome: Boolean,
        val workbenchUrl: String,
        val plainRdbga: String,
        val base64Rdbga: String
    )

    @JvmStatic
    @Throws(BusinessException::class)
    fun openWorkbenchWithRdbga(
        project: Project,
        targetUrlOverride: String? = null
    ): LaunchOutcome {
        val bipSettings = BipProjectSettings.getInstance(project)
        val workbenchOrigin = bipSettings.effectiveWorkbenchOrigin()
        if (workbenchOrigin.isBlank()) {
            throw BusinessException("请先在「Tools -> Yon DevTools -> YonBIP 旗舰版」中配置旗舰版工作台地址")
        }
        val targetUrl = targetUrlOverride?.trim()?.takeIf { it.isNotEmpty() } ?: workbenchOrigin
        val resolvedRdbga = RdbgaCodec.resolveForProject(project)
        val profileDir = resolveProfileDirectory(project)
        Files.createDirectories(profileDir)

        val existingPort = findAliveDebugPort(profileDir)
        val reused: Boolean
        val port: Int
        if (existingPort != null) {
            port = existingPort
            reused = true
        } else {
            val chromeExe = resolveChromeExecutable(bipSettings.state.chromeExecutablePath)
            port = allocateDebugPort()
            val instanceId = UUID.randomUUID().toString()
            val args = buildChromeArguments(port, profileDir, "about:blank", instanceId)
            val launchedProcess = try {
                GeneralCommandLine(chromeExe.toAbsolutePath().toString())
                    .withParameters(args)
                    .createProcess()
            } catch (e: Exception) {
                throw BusinessException("启动独立 Chrome 实例失败 (${chromeExe}): ${e.message}")
            }
            val pid = runCatching { launchedProcess.pid() }.getOrDefault(-1L)
            val browserWsUrl = awaitBrowserWebSocketUrl(port)
            rememberDebugInstance(
                profileDir = profileDir,
                marker = DebugInstanceMarker(
                    port = port,
                    pid = pid,
                    profileDir = profileDir.toAbsolutePath().normalize().toString(),
                    instanceId = instanceId,
                    browserWsUrl = browserWsUrl
                )
            )
            reused = false
        }

        val targetHost = runCatching { URI.create(workbenchOrigin).host }.getOrNull()
        val pageTarget = awaitOrCreatePageTarget(port, targetHost)
        injectCookieAndNavigate(
            wsUrl = pageTarget.webSocketDebuggerUrl,
            currentTabUrl = pageTarget.url,
            workbenchOrigin = workbenchOrigin,
            navigateUrl = targetUrl,
            base64Rdbga = resolvedRdbga.base64
        )
        val profileKey = profileDir.toAbsolutePath().normalize().toString()
        if (resolvedRdbga.base64.isNotBlank()) {
            lastManagedRdbgaByProfile[profileKey] = resolvedRdbga.base64
        }
        runCatching { syncCookiesOnce(project, port) }
        ensureCookieSyncWatchdog(project)

        return LaunchOutcome(
            debugPort = port,
            reusedExistingChrome = reused,
            workbenchUrl = targetUrl,
            plainRdbga = resolvedRdbga.plain,
            base64Rdbga = resolvedRdbga.base64
        )
    }

    /**
     * Queries the project's active debug Chrome instance (if running) via CDP to extract
     * session cookies (`yht_access_token`, etc.) for [originUrl]. Never spawns Chrome on its own.
     */
    @JvmStatic
    fun extractCookiesForOrigin(project: Project, originUrl: String): String? {
        if (originUrl.isBlank()) return null
        val normalizedOrigin = BipEndpointResolver.normalizeOrigin(originUrl)
        val profileDir = runCatching { resolveProfileDirectory(project) }.getOrNull() ?: return null
        val alivePort = findAliveDebugPort(profileDir) ?: return null

        return try {
            val targetHost = runCatching { URI.create(normalizedOrigin).host }.getOrNull()
            val listResp = httpGetLocal("http://127.0.0.1:$alivePort/json", timeoutMs = 1200)
            val pageTarget = if (listResp != null) selectPageTarget(listResp, targetHost) else null

            if (pageTarget != null) {
                CdpWebSocketSession.connect(pageTarget.webSocketDebuggerUrl).use { session ->
                    session.send("Network.enable", JsonObject())
                    val params = JsonObject().apply {
                        add("urls", JsonArray().apply { add(normalizedOrigin) })
                    }
                    val resp = session.send("Network.getCookies", params)
                    val cookies = resp.getAsJsonObject("result")?.getAsJsonArray("cookies") ?: return null
                    filterAndFormatCookiesForOrigin(cookies, normalizedOrigin)
                }
            } else {
                val verResp = httpGetLocal("http://127.0.0.1:$alivePort/json/version", timeoutMs = 1200)
                    ?: return null
                val browserWs = JsonParser.parseString(verResp).asJsonObject
                    .get("webSocketDebuggerUrl")?.asString?.takeIf { it.isNotBlank() } ?: return null
                CdpWebSocketSession.connect(browserWs).use { session ->
                    val resp = session.send("Storage.getCookies", JsonObject())
                    val cookies = resp.getAsJsonObject("result")?.getAsJsonArray("cookies") ?: return null
                    filterAndFormatCookiesForOrigin(cookies, normalizedOrigin)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * If the project's isolated debug Chrome is alive, immediately mirrors workbench session cookies
     * (`yht_access_token`, `tenantid`, `XSRF-TOKEN`, `rdbga`, etc.) to local frontend origins
     * (`127.0.0.1`, `localhost`, and the configured local bind IP) and keeps a lightweight background
     * CDP watchdog running while Chrome stays open (handling delayed login, tenant switch, or cache clear).
     */
    @JvmStatic
    fun syncIfAliveAndEnsureWatchdog(project: Project) {
        if (project.isDisposed) return
        val profileDir = runCatching { resolveProfileDirectory(project) }.getOrNull() ?: return
        val alivePort = findAliveDebugPort(profileDir) ?: return
        runCatching { syncCookiesOnce(project, alivePort) }
        ensureCookieSyncWatchdog(project)
    }

    private fun ensureCookieSyncWatchdog(project: Project) {
        if (project.isDisposed) return
        val profileDir = runCatching { resolveProfileDirectory(project) }.getOrNull() ?: return
        val key = profileDir.toAbsolutePath().normalize().toString()
        activeWatchdogsByProfile.compute(key) { _, existing ->
            if (existing != null && !existing.isDone && !existing.isCancelled) {
                return@compute existing
            }
            lateinit var holder: ScheduledFuture<*>
            holder = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay({
                if (project.isDisposed) {
                    activeWatchdogsByProfile.remove(key, holder)
                    holder.cancel(false)
                    return@scheduleWithFixedDelay
                }
                val port = findAliveDebugPort(profileDir)
                if (port == null) {
                    activeWatchdogsByProfile.remove(key, holder)
                    holder.cancel(false)
                    return@scheduleWithFixedDelay
                }
                runCatching { syncCookiesOnce(project, port) }
            }, 2L, 2L, TimeUnit.SECONDS)
            holder
        }
    }

    private fun syncCookiesOnce(project: Project, port: Int) {
        val bipSettings = BipProjectSettings.getInstance(project)
        val workbenchOrigin = bipSettings.effectiveWorkbenchOrigin()
        if (workbenchOrigin.isBlank()) return
        val resolvedRdbga = RdbgaCodec.resolveForProject(project)
        val bindIp = runCatching {
            BipNetworkUtil.resolveLocalBindIpv4(
                bipSettings.state.serverBindAddress,
                bipSettings.state.serverBindAddressPattern
            )
        }.getOrNull()
        val localOrigins = buildLocalMirrorOrigins(bindIp)

        val verResp = httpGetLocal("http://127.0.0.1:$port/json/version", timeoutMs = 1200) ?: return
        val browserWs = runCatching {
            JsonParser.parseString(verResp).asJsonObject.get("webSocketDebuggerUrl")?.asString
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return

        CdpWebSocketSession.connect(browserWs).use { session ->
            val getResp = session.send("Storage.getCookies", JsonObject())
            val allCookies = getResp.getAsJsonObject("result")?.getAsJsonArray("cookies") ?: return
            val profileKey = resolveProfileDirectory(project).toAbsolutePath().normalize().toString()
            persistWorkbenchSessionCookieIfChanged(project, profileKey, allCookies, workbenchOrigin)
            val previousKeys = mirroredCookieKeysByProfile[profileKey].orEmpty()
            val previousManagedRdbga = lastManagedRdbgaByProfile[profileKey]
            val plan = computeCookieSyncPlan(
                allCookies = allCookies,
                workbenchOrigin = workbenchOrigin,
                base64Rdbga = resolvedRdbga.base64,
                localOrigins = localOrigins,
                previouslyMirroredKeys = previousKeys,
                lastManagedRdbga = previousManagedRdbga
            )
            mirroredCookieKeysByProfile[profileKey] = plan.activeMirroredKeys
            if (plan.cookiesToDelete.isNotEmpty()) {
                session.send("Network.enable", JsonObject())
                for (del in plan.cookiesToDelete) {
                    val delParams = JsonObject().apply {
                        addProperty("name", del.name)
                        addProperty("url", del.url)
                        addProperty("path", del.path)
                    }
                    runCatching { session.send("Network.deleteCookies", delParams) }
                }
            }
            val toSet = plan.cookiesToSet
            if (toSet != null && toSet.size() > 0) {
                val setParams = JsonObject().apply { add("cookies", toSet) }
                session.send("Storage.setCookies", setParams)
            }
            if (resolvedRdbga.base64.isNotBlank()) {
                lastManagedRdbgaByProfile[profileKey] = resolvedRdbga.base64
            } else {
                lastManagedRdbgaByProfile.remove(profileKey)
            }
        }
    }

    @JvmStatic
    fun buildLocalMirrorOrigins(bindIpv4: String?): List<String> {
        val origins = linkedSetOf(
            "http://127.0.0.1/",
            "http://localhost/",
            "https://127.0.0.1/",
            "https://localhost/"
        )
        val ip = bindIpv4?.trim().orEmpty()
        if (ip.isNotEmpty() && ip != "127.0.0.1" && !ip.equals("localhost", ignoreCase = true)) {
            origins.add("http://$ip/")
            origins.add("https://$ip/")
        }
        return origins.toList()
    }

    private data class ParsedBrowserCookie(
        val name: String,
        val value: String,
        val cleanDomain: String,
        val path: String,
        val httpOnly: Boolean,
        val expires: Double?
    )

    /**
     * Computes the `Storage.setCookies` array needed to keep `rdbga` on [workbenchOrigin] alive and
     * mirror all authenticated session cookies from [workbenchOrigin] onto [localOrigins].
     * Returns `null` when all target origins already hold identical cookie values.
     */
    data class LocalCookieDeletion(
        val name: String,
        val url: String,
        val path: String
    )

    data class CookieSyncPlan(
        val cookiesToSet: JsonArray?,
        val cookiesToDelete: List<LocalCookieDeletion>,
        val activeMirroredKeys: Set<Pair<String, String>>
    )

    @JvmStatic
    fun buildMirroredCookiesPayload(
        allCookies: JsonArray,
        workbenchOrigin: String,
        base64Rdbga: String,
        localOrigins: List<String>
    ): JsonArray? = computeCookieSyncPlan(
        allCookies = allCookies,
        workbenchOrigin = workbenchOrigin,
        base64Rdbga = base64Rdbga,
        localOrigins = localOrigins,
        previouslyMirroredKeys = emptySet()
    ).cookiesToSet

    @JvmStatic
    @JvmOverloads
    fun computeCookieSyncPlan(
        allCookies: JsonArray,
        workbenchOrigin: String,
        base64Rdbga: String,
        localOrigins: List<String>,
        previouslyMirroredKeys: Set<Pair<String, String>> = emptySet(),
        lastManagedRdbga: String? = null
    ): CookieSyncPlan {
        val normalizedOrigin = BipEndpointResolver.normalizeOrigin(workbenchOrigin)
        val targetHost = runCatching { URI.create(normalizedOrigin).host?.lowercase() }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: return CookieSyncPlan(null, emptyList(), emptySet())

        val sourceByKey = LinkedHashMap<Pair<String, String>, ParsedBrowserCookie>()
        val existingByHostAndKey = HashMap<Triple<String, String, String>, String>()

        for (el in allCookies) {
            if (!el.isJsonObject) continue
            val obj = el.asJsonObject
            val name = obj.get("name")?.asString?.trim().orEmpty()
            if (name.isEmpty()) continue
            val value = obj.get("value")?.asString.orEmpty()
            val rawDomain = obj.get("domain")?.asString?.trim()?.lowercase().orEmpty()
            val cleanDomain = rawDomain.trimStart('.')
            val path = obj.get("path")?.asString?.takeIf { it.startsWith("/") } ?: "/"
            val httpOnly = obj.get("httpOnly")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
            val expires = obj.get("expires")?.takeIf { it.isJsonPrimitive }?.asDouble

            if (cleanDomain.isNotEmpty()) {
                existingByHostAndKey[Triple(cleanDomain, name, path)] = value
            }

            val domainMatches = cleanDomain.isNotEmpty() &&
                (targetHost == cleanDomain || targetHost.endsWith(".$cleanDomain"))
            if (domainMatches) {
                val key = name to path
                val prev = sourceByKey[key]
                if (prev == null || cleanDomain.length >= prev.cleanDomain.length) {
                    sourceByKey[key] = ParsedBrowserCookie(
                        name = name,
                        value = value,
                        cleanDomain = cleanDomain,
                        path = path,
                        httpOnly = httpOnly,
                        expires = expires
                    )
                }
            }
        }

        val deletions = mutableListOf<LocalCookieDeletion>()
        var workbenchNeedsRdbga = false
        val rdbgaKey = RdbgaCodec.COOKIE_NAME to "/"
        if (base64Rdbga.isNotBlank()) {
            val currentWbRdbga = sourceByKey[rdbgaKey]?.value
            if (currentWbRdbga != base64Rdbga) {
                workbenchNeedsRdbga = true
            }
            sourceByKey[rdbgaKey] = ParsedBrowserCookie(
                name = RdbgaCodec.COOKIE_NAME,
                value = base64Rdbga,
                cleanDomain = targetHost,
                path = "/",
                httpOnly = false,
                expires = null
            )
        } else {
            // Local debug route is empty -> NEVER mirror any stale workbench rdbga onto local dev origins!
            val currentWbRdbga = sourceByKey.remove(rdbgaKey)?.value
            val managedOld = lastManagedRdbga?.trim().orEmpty()
            if (managedOld.isNotEmpty()) {
                // Only remove rdbga when it still matches the exact value previously written by this plugin
                // so a user-defined rdbga cookie is never clobbered.
                if (currentWbRdbga == managedOld) {
                    deletions.add(LocalCookieDeletion(RdbgaCodec.COOKIE_NAME, normalizedOrigin, "/"))
                }
                for (localUrl in localOrigins) {
                    val localHost = runCatching { URI.create(localUrl).host?.lowercase() }.getOrNull().orEmpty()
                    if (localHost.isEmpty()) continue
                    if (existingByHostAndKey[Triple(localHost, RdbgaCodec.COOKIE_NAME, "/")] == managedOld) {
                        deletions.add(LocalCookieDeletion(RdbgaCodec.COOKIE_NAME, localUrl, "/"))
                    }
                }
            }
        }

        val revokedKeys = previouslyMirroredKeys.filter { it != rdbgaKey && it !in sourceByKey }
        if (revokedKeys.isNotEmpty()) {
            for (localUrl in localOrigins) {
                val localHost = runCatching { URI.create(localUrl).host?.lowercase() }.getOrNull().orEmpty()
                if (localHost.isEmpty()) continue
                for ((revokedName, revokedPath) in revokedKeys) {
                    if (Triple(localHost, revokedName, revokedPath) in existingByHostAndKey) {
                        val candidateDel = LocalCookieDeletion(revokedName, localUrl, revokedPath)
                        if (candidateDel !in deletions) {
                            deletions.add(candidateDel)
                        }
                    }
                }
            }
        }

        val activeMirroredKeys = sourceByKey.keys
            .filter { (name, _) -> !name.startsWith("__Host-") && !name.startsWith("__Secure-") }
            .toSet()

        if (sourceByKey.isEmpty() && !workbenchNeedsRdbga) {
            return CookieSyncPlan(null, deletions, activeMirroredKeys)
        }

        val localHostsToCheck = localOrigins.mapNotNull { url ->
            runCatching { URI.create(url).host?.lowercase() }.getOrNull()?.takeIf { it.isNotBlank() }
        }.distinct()

        var localNeedsSync = false
        for (host in localHostsToCheck) {
            for (cookie in sourceByKey.values) {
                if (cookie.name.startsWith("__Host-") || cookie.name.startsWith("__Secure-")) continue
                val existingVal = existingByHostAndKey[Triple(host, cookie.name, cookie.path)]
                if (existingVal != cookie.value) {
                    localNeedsSync = true
                    break
                }
            }
            if (localNeedsSync) break
        }

        if (!workbenchNeedsRdbga && !localNeedsSync) {
            return CookieSyncPlan(null, deletions, activeMirroredKeys)
        }

        val out = JsonArray()
        if (workbenchNeedsRdbga && base64Rdbga.isNotBlank()) {
            out.add(JsonObject().apply {
                addProperty("name", RdbgaCodec.COOKIE_NAME)
                addProperty("value", base64Rdbga)
                addProperty("url", normalizedOrigin)
                if (!isIpLiteralOrLocalhost(targetHost)) {
                    addProperty("domain", targetHost)
                }
                addProperty("path", "/")
            })
        }

        if (localNeedsSync) {
            for (localUrl in localOrigins) {
                val isHttps = localUrl.startsWith("https://", ignoreCase = true)
                for (cookie in sourceByKey.values) {
                    if (!isHttps && (cookie.name.startsWith("__Host-") || cookie.name.startsWith("__Secure-"))) {
                        continue
                    }
                    out.add(JsonObject().apply {
                        addProperty("name", cookie.name)
                        addProperty("value", cookie.value)
                        addProperty("url", localUrl)
                        addProperty("path", cookie.path)
                        addProperty("httpOnly", cookie.httpOnly)
                        addProperty("secure", isHttps)
                        val exp = cookie.expires
                        if (exp != null && exp > 0.0) {
                            addProperty("expires", exp)
                        }
                    })
                }
            }
        }
        val toSet = if (out.size() > 0) out else null
        return CookieSyncPlan(toSet, deletions, activeMirroredKeys)
    }

    @JvmStatic
    @JvmOverloads
    fun buildChromeArguments(
        port: Int,
        profileDir: Path,
        initialUrl: String = "about:blank",
        instanceId: String? = null
    ): List<String> = buildList {
        add("--remote-debugging-port=$port")
        add("--user-data-dir=${profileDir.toAbsolutePath()}")
        add("--remote-allow-origins=*")
        add("--no-first-run")
        add("--no-default-browser-check")
        add("--test-type")
        add("--ignore-certificate-errors")
        add("--disable-web-security")
        add("--allow-running-insecure-content")
        add("--disable-features=SameSiteByDefaultCookies,CookiesWithoutSameSiteMustBeSecure,BlockInsecurePrivateNetworkRequests,PrivateNetworkAccessRespectPreflightResults")
        if (!instanceId.isNullOrBlank()) {
            add("$INSTANCE_ARG_PREFIX$instanceId")
        }
        add(initialUrl)
    }

    @JvmStatic
    fun buildSetRdbgaCookiePayload(
        id: Int,
        targetOriginUrl: String,
        base64Rdbga: String
    ): String {
        val normalizedOrigin = BipEndpointResolver.normalizeOrigin(targetOriginUrl)
        val uri = URI.create(normalizedOrigin)
        val host = uri.host?.trim().orEmpty()
        val params = JsonObject().apply {
            addProperty("name", RdbgaCodec.COOKIE_NAME)
            addProperty("value", base64Rdbga)
            addProperty("url", normalizedOrigin)
            if (host.isNotEmpty() && !isIpLiteralOrLocalhost(host)) {
                addProperty("domain", host)
            }
            addProperty("path", "/")
        }
        val root = JsonObject().apply {
            addProperty("id", id)
            addProperty("method", "Network.setCookie")
            add("params", params)
        }
        return gson.toJson(root)
    }

    @JvmStatic
    fun selectPageTarget(jsonArrayText: String, preferredHost: String?): CdpPageTarget? {
        return try {
            val arr = JsonParser.parseString(jsonArrayText).asJsonArray
            val pages = mutableListOf<CdpPageTarget>()
            for (el in arr) {
                if (!el.isJsonObject) continue
                val obj = el.asJsonObject
                val type = obj.get("type")?.asString.orEmpty()
                val wsUrl = obj.get("webSocketDebuggerUrl")?.asString.orEmpty()
                if (type == "page" && wsUrl.isNotBlank()) {
                    pages.add(
                        CdpPageTarget(
                            id = obj.get("id")?.asString.orEmpty(),
                            url = obj.get("url")?.asString.orEmpty(),
                            webSocketDebuggerUrl = wsUrl
                        )
                    )
                }
            }
            if (pages.isEmpty()) return null
            if (!preferredHost.isNullOrBlank()) {
                val matching = pages.firstOrNull { page ->
                    val pageHost = runCatching { URI.create(page.url).host }.getOrNull()
                    pageHost != null && pageHost.equals(preferredHost, ignoreCase = true)
                }
                if (matching != null) return matching
            }
            pages.first()
        } catch (_: Exception) {
            null
        }
    }

    private fun persistWorkbenchSessionCookieIfChanged(
        project: Project,
        profileKey: String,
        allCookies: JsonArray,
        workbenchOrigin: String
    ) {
        val formatted = filterAndFormatCookiesForOrigin(allCookies, workbenchOrigin)
        if (!formatted.isNullOrBlank()) {
            val prev = persistedSessionCookiesByProfile.put(profileKey, formatted)
            if (prev != formatted) {
                runCatching { BipCredentialStore.setAutoSessionCookie(project, formatted, workbenchOrigin) }
            }
        } else if (persistedSessionCookiesByProfile.remove(profileKey) != null) {
            // Workbench logged out while debug Chrome was running -> revoke auto-cached session cookie only
            runCatching { BipCredentialStore.setAutoSessionCookie(project, "", workbenchOrigin) }
        }
    }

    @JvmStatic
    fun filterAndFormatCookiesForOrigin(cookiesArray: JsonArray, originUrl: String): String? {
        val normalizedOrigin = BipEndpointResolver.normalizeOrigin(originUrl)
        val targetHost = runCatching { URI.create(normalizedOrigin).host?.lowercase() }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: return null

        val matched = LinkedHashMap<String, Pair<String, Int>>()
        for (el in cookiesArray) {
            if (!el.isJsonObject) continue
            val obj = el.asJsonObject
            val name = obj.get("name")?.asString?.trim().orEmpty()
            val value = obj.get("value")?.asString.orEmpty()
            val rawDomain = obj.get("domain")?.asString?.trim()?.lowercase().orEmpty()
            val cleanDomain = rawDomain.trimStart('.')
            val rawPath = obj.get("path")?.asString?.trim().orEmpty()
            if (name.isEmpty()) continue
            // Only send root-scoped cookies ("/" or unspecified) to origin-wide endpoints so sub-path
            // cookies like CAS `/cas` TGC/JSESSIONID do not leak or clobber the root session cookie.
            if (rawPath.isNotEmpty() && rawPath != "/") continue
            val domainMatches = cleanDomain.isEmpty() ||
                targetHost == cleanDomain ||
                targetHost.endsWith(".$cleanDomain")
            if (domainMatches) {
                val prev = matched[name]
                if (prev == null || cleanDomain.length >= prev.second) {
                    matched[name] = value to cleanDomain.length
                }
            }
        }

        // Aligned with official YonCode (`Xm`): only treat as authenticated when `yht_access_token` is present
        val hasAccessToken = matched.entries.any { (name, pair) ->
            name.equals(SESSION_TOKEN_COOKIE_NAME, ignoreCase = true) && pair.first.isNotBlank()
        }
        if (!hasAccessToken) {
            return null
        }
        return matched.entries.joinToString("; ") { "${it.key}=${it.value.first}" }
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun resolveChromeExecutable(configuredPath: String?): Path {
        val custom = configuredPath?.trim().orEmpty()
        if (custom.isNotEmpty()) {
            val customPath = Paths.get(custom)
            if (SystemInfo.isMac && customPath.isDirectory() && custom.endsWith(".app")) {
                val macInner = resolveMacAppExecutable(customPath)
                if (macInner != null) return macInner
            }
            if (customPath.isRegularFile()) {
                return customPath
            }
            throw BusinessException("配置的 Chrome 可执行文件不存在: $custom")
        }

        val candidates = mutableListOf<Path>()
        val userHome = System.getProperty("user.home").orEmpty()
        when {
            SystemInfo.isMac -> {
                candidates.add(Paths.get("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"))
                if (userHome.isNotEmpty()) {
                    candidates.add(Paths.get(userHome, "Applications/Google Chrome.app/Contents/MacOS/Google Chrome"))
                }
                candidates.add(Paths.get("/Applications/Chromium.app/Contents/MacOS/Chromium"))
                candidates.add(Paths.get("/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge"))
            }
            SystemInfo.isWindows -> {
                listOfNotNull(
                    System.getenv("ProgramFiles"),
                    System.getenv("ProgramFiles(x86)"),
                    System.getenv("LocalAppData")
                ).filter { it.isNotBlank() }.forEach { root ->
                    candidates.add(Paths.get(root, "Google/Chrome/Application/chrome.exe"))
                    candidates.add(Paths.get(root, "Microsoft/Edge/Application/msedge.exe"))
                }
            }
            else -> {
                val linuxNames = listOf("google-chrome", "google-chrome-stable", "chromium-browser", "chromium")
                val pathDirs = System.getenv("PATH").orEmpty()
                    .split(File.pathSeparator)
                    .filter { it.isNotBlank() }
                    .map { Paths.get(it) } + listOf(Paths.get("/usr/bin"), Paths.get("/usr/local/bin"))
                for (dir in pathDirs.distinct()) {
                    for (bin in linuxNames) {
                        candidates.add(dir.resolve(bin))
                    }
                }
            }
        }

        for (candidate in candidates) {
            if (candidate.exists() && candidate.isRegularFile()) {
                return candidate
            }
        }
        throw BusinessException("未在系统中检测到 Google Chrome，请在「Tools -> Yon DevTools -> YonBIP 旗舰版」中指定 Chrome 可执行文件路径")
    }

    @JvmStatic
    fun resolveProfileDirectory(project: Project): Path =
        YonDevToolsPaths.chromeProfileDir(project)

    enum class DebugInstanceProbeStatus {
        VERIFIED_ALIVE,
        INDETERMINATE,
        DEAD
    }

    data class DebugInstanceProbeResult(
        val status: DebugInstanceProbeStatus,
        val port: Int? = null,
        val marker: DebugInstanceMarker? = null
    )

    @JvmStatic
    fun isProjectChromeAlive(project: Project): Boolean {
        val profileDir = runCatching { resolveProfileDirectory(project) }.getOrNull() ?: return false
        return probeDebugInstance(profileDir).status == DebugInstanceProbeStatus.VERIFIED_ALIVE
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun cleanProjectChromeProfile(project: Project) {
        val profileDir = resolveProfileDirectory(project)
        if (!profileDir.exists()) return
        val probe = probeDebugInstance(profileDir)
        if (probe.status == DebugInstanceProbeStatus.VERIFIED_ALIVE ||
            probe.status == DebugInstanceProbeStatus.INDETERMINATE
        ) {
            throw BusinessException("当前项目的独立联调 Chrome 仍在运行（或调试端点暂未响应），请先关闭该 Chrome 窗口后再清理浏览器缓存")
        }
        val key = profileDir.toAbsolutePath().normalize().toString()
        activeMarkersByProfile.remove(key)
        mirroredCookieKeysByProfile.remove(key)
        lastManagedRdbgaByProfile.remove(key)
        persistedSessionCookiesByProfile.remove(key)
        runCatching { BipCredentialStore.setAutoSessionCookie(project, "") }
        YonDevToolsPaths.deleteRecursivelyQuietly(profileDir)
    }

    internal fun isIpLiteralOrLocalhost(host: String): Boolean {
        val lower = host.lowercase()
        return lower == "localhost" || IPV4_LITERAL_REGEX.matches(lower) || lower.contains(':')
    }

    private fun resolveMacAppExecutable(appBundle: Path): Path? {
        val macOsDir = appBundle.resolve("Contents/MacOS")
        if (!macOsDir.isDirectory()) return null
        val standard = macOsDir.resolve("Google Chrome")
        if (standard.isRegularFile()) return standard
        return runCatching {
            Files.list(macOsDir).use { stream ->
                stream.filter { it.isRegularFile() }.findFirst().orElse(null)
            }
        }.getOrNull()
    }

    @JvmStatic
    fun verifyDebugInstanceIdentity(
        marker: DebugInstanceMarker,
        expectedProfileDir: Path,
        liveBrowserWsUrl: String?,
        processAliveChecker: (Long) -> Boolean = { pid ->
            ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
        },
        processCommandLineProvider: (Long) -> String? = { pid ->
            ProcessHandle.of(pid).map { handle ->
                val info = handle.info()
                val args = info.arguments().orElse(null)?.joinToString(" ").orEmpty()
                val cmd = info.commandLine().orElse("").orEmpty()
                if (cmd.isNotBlank()) cmd else args
            }.orElse(null)
        }
    ): Boolean {
        if (marker.port <= 0) return false
        val expectedNorm = expectedProfileDir.toAbsolutePath().normalize().toString()
        if (marker.profileDir != expectedNorm) return false
        if (marker.instanceId.isBlank() || marker.browserWsUrl.isBlank()) return false
        if (liveBrowserWsUrl.isNullOrBlank() || liveBrowserWsUrl != marker.browserWsUrl) return false
        if (marker.pid > 0L) {
            if (!processAliveChecker(marker.pid)) return false
            val cmdLine = runCatching { processCommandLineProvider(marker.pid) }.getOrNull().orEmpty()
            if (cmdLine.isNotBlank()) {
                if (cmdLine.contains("--user-data-dir=") && !cmdLine.contains(expectedNorm)) {
                    return false
                }
                if (cmdLine.contains(INSTANCE_ARG_PREFIX) &&
                    !cmdLine.contains("$INSTANCE_ARG_PREFIX${marker.instanceId}")
                ) {
                    return false
                }
            }
        }
        return true
    }

    internal fun parseDebugInstanceMarker(raw: String): DebugInstanceMarker? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{")) return null
        return runCatching {
            val obj = JsonParser.parseString(trimmed).asJsonObject
            val port = obj.get("port")?.asInt ?: return null
            val pid = obj.get("pid")?.asLong ?: -1L
            val profileDir = obj.get("profileDir")?.asString.orEmpty()
            val instanceId = obj.get("instanceId")?.asString.orEmpty()
            val browserWsUrl = obj.get("browserWsUrl")?.asString.orEmpty()
            if (port <= 0 || profileDir.isBlank() || instanceId.isBlank() || browserWsUrl.isBlank()) {
                null
            } else {
                DebugInstanceMarker(port, pid, profileDir, instanceId, browserWsUrl)
            }
        }.getOrNull()
    }

    internal fun serializeDebugInstanceMarker(marker: DebugInstanceMarker): String {
        val obj = JsonObject().apply {
            addProperty("port", marker.port)
            addProperty("pid", marker.pid)
            addProperty("profileDir", marker.profileDir)
            addProperty("instanceId", marker.instanceId)
            addProperty("browserWsUrl", marker.browserWsUrl)
        }
        return gson.toJson(obj)
    }

    internal fun probeDebugInstance(
        profileDir: Path,
        browserWsUrlFetcher: (Int) -> String? = ::fetchBrowserWebSocketUrl,
        processAliveChecker: (Long) -> Boolean = { pid ->
            ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
        },
        processCommandLineProvider: (Long) -> String? = { pid ->
            ProcessHandle.of(pid).map { handle ->
                val info = handle.info()
                val args = info.arguments().orElse(null)?.joinToString(" ").orEmpty()
                val cmd = info.commandLine().orElse("").orEmpty()
                if (cmd.isNotBlank()) cmd else args
            }.orElse(null)
        }
    ): DebugInstanceProbeResult {
        val normProfile = profileDir.toAbsolutePath().normalize()
        val key = normProfile.toString()
        val markerFile = normProfile.resolve(PORT_MARKER_FILE)

        fun evaluateMarker(marker: DebugInstanceMarker): DebugInstanceProbeStatus {
            val liveWs = browserWsUrlFetcher(marker.port)
            if (verifyDebugInstanceIdentity(marker, normProfile, liveWs, processAliveChecker, processCommandLineProvider)) {
                return DebugInstanceProbeStatus.VERIFIED_ALIVE
            }
            // If endpoint is temporarily unreachable (null/blank), but the recorded browser PID is still alive
            // and its command line does not contradict this profile/instance, preserve records as INDETERMINATE!
            if (liveWs.isNullOrBlank() &&
                marker.profileDir == key &&
                marker.instanceId.isNotBlank() &&
                marker.browserWsUrl.isNotBlank() &&
                marker.pid > 0L &&
                processAliveChecker(marker.pid)
            ) {
                val cmdLine = runCatching { processCommandLineProvider(marker.pid) }.getOrNull().orEmpty()
                val contradictsProfile = cmdLine.contains("--user-data-dir=") && !cmdLine.contains(key)
                val contradictsInstance = cmdLine.contains(INSTANCE_ARG_PREFIX) &&
                    !cmdLine.contains("$INSTANCE_ARG_PREFIX${marker.instanceId}")
                if (!contradictsProfile && !contradictsInstance) {
                    return DebugInstanceProbeStatus.INDETERMINATE
                }
            }
            return DebugInstanceProbeStatus.DEAD
        }

        val cached = activeMarkersByProfile[key]
        if (cached != null) {
            when (evaluateMarker(cached)) {
                DebugInstanceProbeStatus.VERIFIED_ALIVE ->
                    return DebugInstanceProbeResult(DebugInstanceProbeStatus.VERIFIED_ALIVE, cached.port, cached)
                DebugInstanceProbeStatus.INDETERMINATE ->
                    return DebugInstanceProbeResult(DebugInstanceProbeStatus.INDETERMINATE, null, cached)
                DebugInstanceProbeStatus.DEAD ->
                    activeMarkersByProfile.remove(key, cached)
            }
        }

        if (markerFile.isRegularFile()) {
            val raw = runCatching { Files.readString(markerFile, StandardCharsets.UTF_8) }.getOrNull().orEmpty()
            val parsed = parseDebugInstanceMarker(raw)
            if (parsed != null) {
                when (evaluateMarker(parsed)) {
                    DebugInstanceProbeStatus.VERIFIED_ALIVE -> {
                        activeMarkersByProfile[key] = parsed
                        return DebugInstanceProbeResult(DebugInstanceProbeStatus.VERIFIED_ALIVE, parsed.port, parsed)
                    }
                    DebugInstanceProbeStatus.INDETERMINATE -> {
                        activeMarkersByProfile[key] = parsed
                        return DebugInstanceProbeResult(DebugInstanceProbeStatus.INDETERMINATE, null, parsed)
                    }
                    DebugInstanceProbeStatus.DEAD -> Unit
                }
            }
            // Confirmed dead, hijacked by another browser/instance, or corrupt marker -> safe to delete
            runCatching { Files.deleteIfExists(markerFile) }
        }
        activeMarkersByProfile.remove(key)
        return DebugInstanceProbeResult(DebugInstanceProbeStatus.DEAD)
    }

    internal fun findAliveDebugPort(
        profileDir: Path,
        browserWsUrlFetcher: (Int) -> String? = ::fetchBrowserWebSocketUrl,
        processAliveChecker: (Long) -> Boolean = { pid ->
            ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
        },
        processCommandLineProvider: (Long) -> String? = { pid ->
            ProcessHandle.of(pid).map { handle ->
                val info = handle.info()
                val args = info.arguments().orElse(null)?.joinToString(" ").orEmpty()
                val cmd = info.commandLine().orElse("").orEmpty()
                if (cmd.isNotBlank()) cmd else args
            }.orElse(null)
        }
    ): Int? {
        val probe = probeDebugInstance(profileDir, browserWsUrlFetcher, processAliveChecker, processCommandLineProvider)
        return if (probe.status == DebugInstanceProbeStatus.VERIFIED_ALIVE) probe.port else null
    }

    internal fun rememberDebugInstance(profileDir: Path, marker: DebugInstanceMarker) {
        val normProfile = profileDir.toAbsolutePath().normalize()
        val key = normProfile.toString()
        activeMarkersByProfile[key] = marker
        runCatching {
            Files.createDirectories(normProfile)
            Files.writeString(
                normProfile.resolve(PORT_MARKER_FILE),
                serializeDebugInstanceMarker(marker),
                StandardCharsets.UTF_8
            )
        }
    }

    private fun fetchBrowserWebSocketUrl(port: Int): String? {
        val body = httpGetLocal("http://127.0.0.1:$port/json/version", timeoutMs = 700) ?: return null
        return runCatching {
            JsonParser.parseString(body).asJsonObject.get("webSocketDebuggerUrl")?.asString
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun awaitBrowserWebSocketUrl(port: Int): String {
        val deadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < deadline) {
            val wsUrl = fetchBrowserWebSocketUrl(port)
            if (!wsUrl.isNullOrBlank()) {
                return wsUrl
            }
            Thread.sleep(200)
        }
        return ""
    }

    private fun allocateDebugPort(): Int {
        for (port in CDP_PORT_START..CDP_PORT_END) {
            if (BipNetworkUtil.isLocalPortAvailable(port)) {
                return port
            }
        }
        return try {
            ServerSocket(0).use { it.localPort }
        } catch (e: Exception) {
            throw BusinessException("无法分配可用的 Chrome 远程调试端口: ${e.message}")
        }
    }

    private fun awaitOrCreatePageTarget(port: Int, preferredHost: String?): CdpPageTarget {
        val deadline = System.currentTimeMillis() + 10_000L
        var endpointReady = false
        while (System.currentTimeMillis() < deadline) {
            val listText = httpGetLocal("http://127.0.0.1:$port/json", timeoutMs = 1000)
            if (listText != null) {
                endpointReady = true
                val target = selectPageTarget(listText, preferredHost)
                if (target != null) {
                    return target
                }
                val created = createNewBlankTab(port)
                if (created != null) {
                    return created
                }
            }
            Thread.sleep(250)
        }
        val reason = if (endpointReady) "未获取到可用的页面调试句柄" else "Chrome CDP 端口 $port 响应超时"
        throw BusinessException("连接独立 Chrome 远程调试端口失败: $reason")
    }

    private fun createNewBlankTab(port: Int): CdpPageTarget? {
        for (method in listOf("PUT", "GET")) {
            try {
                val reqBuilder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/json/new?about:blank"))
                    .timeout(Duration.ofSeconds(2))
                val req = if (method == "PUT") {
                    reqBuilder.PUT(HttpRequest.BodyPublishers.noBody()).build()
                } else {
                    reqBuilder.GET().build()
                }
                val resp = localHttpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                if (resp.statusCode() in 200..299) {
                    val obj = JsonParser.parseString(resp.body()).asJsonObject
                    val wsUrl = obj.get("webSocketDebuggerUrl")?.asString.orEmpty()
                    if (wsUrl.isNotBlank()) {
                        return CdpPageTarget(
                            id = obj.get("id")?.asString.orEmpty(),
                            url = obj.get("url")?.asString.orEmpty(),
                            webSocketDebuggerUrl = wsUrl
                        )
                    }
                }
            } catch (_: Exception) {
                // try fallback method
            }
        }
        return null
    }

    private fun injectCookieAndNavigate(
        wsUrl: String,
        currentTabUrl: String,
        workbenchOrigin: String,
        navigateUrl: String,
        base64Rdbga: String
    ) {
        CdpWebSocketSession.connect(wsUrl).use { session ->
            session.send("Page.enable", JsonObject())
            session.send("Network.enable", JsonObject())

            if (base64Rdbga.isNotBlank()) {
                val rawCookieCmd = buildSetRdbgaCookiePayload(
                    id = session.nextId(),
                    targetOriginUrl = workbenchOrigin,
                    base64Rdbga = base64Rdbga
                )
                session.sendRawWithId(rawCookieCmd)
            } else {
                val host = runCatching { URI.create(workbenchOrigin).host }.getOrNull().orEmpty()
                val delParams = JsonObject().apply {
                    addProperty("name", RdbgaCodec.COOKIE_NAME)
                    addProperty("url", workbenchOrigin)
                    if (host.isNotEmpty() && !isIpLiteralOrLocalhost(host)) {
                        addProperty("domain", host)
                    }
                    addProperty("path", "/")
                }
                session.send("Network.deleteCookies", delParams)
            }

            val currentHost = runCatching { URI.create(currentTabUrl).host }.getOrNull()
            val targetHost = runCatching { URI.create(navigateUrl).host }.getOrNull()
            val alreadyOnWorkbench = currentHost != null && targetHost != null &&
                currentHost.equals(targetHost, ignoreCase = true)

            if (alreadyOnWorkbench) {
                session.send("Page.reload", JsonObject())
            } else {
                val navParams = JsonObject().apply { addProperty("url", navigateUrl) }
                session.send("Page.navigate", navParams)
            }
            session.send("Page.bringToFront", JsonObject())
        }
    }

    private fun httpGetLocal(url: String, timeoutMs: Long): String? {
        return try {
            val req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(timeoutMs))
                .GET()
                .build()
            val resp = localHttpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            if (resp.statusCode() in 200..299) resp.body() else null
        } catch (_: Exception) {
            null
        }
    }

    private class CdpWebSocketSession private constructor(
        private val idSeq: AtomicInteger,
        private val pending: ConcurrentHashMap<Int, CompletableFuture<JsonObject>>,
        private val webSocket: WebSocket
    ) : AutoCloseable {

        fun nextId(): Int = idSeq.incrementAndGet()

        fun send(method: String, params: JsonObject): JsonObject {
            val id = nextId()
            val payload = JsonObject().apply {
                addProperty("id", id)
                addProperty("method", method)
                add("params", params)
            }
            return sendWithFuture(id, gson.toJson(payload))
        }

        fun sendRawWithId(rawJson: String): JsonObject {
            val id = JsonParser.parseString(rawJson).asJsonObject.get("id").asInt
            return sendWithFuture(id, rawJson)
        }

        private fun sendWithFuture(id: Int, jsonText: String): JsonObject {
            val future = CompletableFuture<JsonObject>()
            pending[id] = future
            return try {
                webSocket.sendText(jsonText, true).get(5, TimeUnit.SECONDS)
                val resp = future.get(8, TimeUnit.SECONDS)
                if (resp.has("error")) {
                    val errMsg = resp.getAsJsonObject("error")?.get("message")?.asString ?: resp.toString()
                    throw BusinessException("Chrome CDP 指令执行失败: $errMsg")
                }
                resp
            } catch (e: BusinessException) {
                throw e
            } catch (e: Exception) {
                throw BusinessException("Chrome CDP WebSocket 通信异常: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                pending.remove(id)
            }
        }

        override fun close() {
            runCatching {
                webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(1, TimeUnit.SECONDS)
            }.onFailure {
                runCatching { webSocket.abort() }
            }
        }

        companion object {
            fun connect(wsUrl: String): CdpWebSocketSession {
                val pending = ConcurrentHashMap<Int, CompletableFuture<JsonObject>>()
                val frameBuffer = StringBuilder()
                val listener = object : WebSocket.Listener {
                    override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                        frameBuffer.append(data)
                        if (last) {
                            val fullText = frameBuffer.toString()
                            frameBuffer.setLength(0)
                            runCatching {
                                val obj = JsonParser.parseString(fullText).asJsonObject
                                if (obj.has("id") && !obj.get("id").isJsonNull) {
                                    pending[obj.get("id").asInt]?.complete(obj)
                                }
                            }
                        }
                        webSocket.request(1)
                        return null
                    }

                    override fun onError(webSocket: WebSocket, error: Throwable) {
                        pending.values.forEach { it.completeExceptionally(error) }
                    }
                }
                val ws = try {
                    localHttpClient.newWebSocketBuilder()
                        .connectTimeout(Duration.ofSeconds(5))
                        .buildAsync(URI.create(wsUrl), listener)
                        .get(5, TimeUnit.SECONDS)
                } catch (e: Exception) {
                    throw BusinessException("无法连接 Chrome CDP WebSocket ($wsUrl): ${e.message}")
                }
                return CdpWebSocketSession(AtomicInteger(0), pending, ws)
            }
        }
    }
}
