package com.tanner.bip.config

import com.google.gson.JsonParser
import com.intellij.openapi.Disposable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageType
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.tanner.bip.client.BipEndpointResolver
import com.tanner.bip.client.BipHttpClient
import com.tanner.bip.client.BipNetworkUtil
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications
import com.tanner.ui.UapUiComponents
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.event.DocumentEvent
import javax.swing.text.JTextComponent

class BipConfigPanel(private val project: Project) : Disposable {

    val workbenchUrlField = JBTextField().apply {
        emptyText.text = "例如：https://bip-daily.yonyoucloud.com"
    }
    val ymsCloudUrlField = JBTextField().apply {
        emptyText.text = "选填，留空则默认与工作台地址一致"
    }
    val yprUrlField = JBTextField().apply {
        emptyText.text = "选填，留空则默认与 YMSCloud 地址一致"
    }
    val envCodeField = JBTextField().apply {
        emptyText.text = "默认 dev（如 dev / test / pre / online）"
    }
    val accessKeyField = JBTextField().apply {
        emptyText.text = "平台 AccessKey"
    }
    val accessSecretField = JBPasswordField().apply {
        emptyText.text = "平台 AccessSecret（加密存储于系统钥匙串）"
    }

    val ymsHomeBrowseField = UapUiComponents.createDirectoryBrowseField(
        project = project,
        chooserTitle = "选择本地 YMS Home 目录",
        emptyText = "选填，留空默认使用 <当前项目>/yms-home",
        fallbackPathSupplier = { project.basePath }
    )
    val ymsVersionField = JBTextField().apply {
        emptyText.text = "选填，留空跟随工程 pom.xml（如 25.7.0-RELEASE）"
    }
    val ymsPluginVersionField = JBTextField().apply {
        emptyText.text = "无本地微服务工程时使用（默认 8.3.1-SNAPSHOT）"
    }
    val bindAddressField = JBTextField().apply {
        val detected = BipNetworkUtil.resolveLocalBindIpv4()
        emptyText.text = "选填，留空自动探测本机局域网/VPN 网卡（当前探测：$detected）"
    }
    val bindPatternField = JBTextField().apply {
        emptyText.text = "选填，网卡 IP 正则过滤（如 ^10\\.20\\.）"
    }
    val serverPortField = JBTextField().apply {
        emptyText.text = "默认 62871"
    }
    val externalRdbgaField = JBTextField().apply {
        emptyText.text = "选填，多机联调附加项（如 modA,/modA@10.1.2.3:62871）"
    }

    val mavenRepoDomainField = JBTextField().apply {
        emptyText.text = "选填，留空则私有云自动跟随工作台地址，公有云默认 ${BipProjectSettings.DEFAULT_MAVEN_REPO_DOMAIN}"
    }
    val mavenRepoUserField = JBTextField().apply {
        emptyText.text = "选填，私服需要认证时填写用户名"
    }
    val mavenRepoPassField = JBPasswordField().apply {
        emptyText.text = "选填，私服密码（加密存储）"
    }
    val npmRegistryField = JBTextField().apply {
        emptyText.text = "选填，留空自动探测：公网可达优先用 repo.yyrd.com 全量源，纯内网离线自动回退私有云源"
    }
    val nodeExtraCaField = UapUiComponents.createFileBrowseField(
        project = project,
        chooserTitle = "选择企业根 CA 证书文件 (PEM/CRT)",
        emptyText = "选填，为 Node.js / npm 指定受信任企业 CA (NODE_EXTRA_CA_CERTS)",
        allowedExtensions = setOf("pem", "crt", "cer")
    )
    val npmSkipSslCheck = JBCheckBox("内网自签私服跳过 npm / Node TLS 证书校验").apply {
        toolTipText = "默认关闭（保留 TLS 校验）。仅在内网私服使用未导入的自签证书且未提供企业 CA 文件时按需开启"
    }
    val nodeDirBrowseField = UapUiComponents.createDirectoryBrowseField(
        project = project,
        chooserTitle = "选择 Node.js / npm 所在目录",
        emptyText = "选填，留空自动探测 fnm / nvm / volta / mise / Homebrew 安装的 Node.js"
    )
    val chromePathBrowseField = UapUiComponents.createFileBrowseField(
        project = project,
        chooserTitle = "选择 Google Chrome 可执行文件",
        emptyText = "选填，留空自动探测系统安装的 Google Chrome"
    )
    val yprCtlVersionField = JBTextField().apply {
        emptyText.text = BipProjectSettings.DEFAULT_YPR_CTL_VERSION
    }
    val yprCtlCustomJarField = UapUiComponents.createFileBrowseField(
        project = project,
        chooserTitle = "选择本地离线 iuap-ypr-ctl.jar",
        emptyText = "选填，留空自动从用友 Maven 仓库按需拉取 iuap-ypr-ctl",
        allowedExtensions = setOf("jar")
    )
    val manualCookieField = JBPasswordField().apply {
        emptyText.text = "选填，仅在需要手动覆盖时填写；留空则自动使用联调 Chrome 捕获的工作台会话"
    }
    private val autoCookieStatusLabel = JBLabel().apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.smallFont()
    }
    private val clearAutoCookieBtn = JButton("清空自动会话").apply {
        toolTipText = "清空从联调 Chrome 自动同步缓存的工作台会话 Cookie"
    }

    private val testConnBtn = JButton("测试平台连接")
    private val statusLabel = JBLabel("所有凭证通过 IDEA PasswordSafe 存储，不污染系统环境变量或全局 Maven/npm 配置").apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.smallFont()
    }

    val component: JPanel

    @Volatile
    private var disposed = false
    private var suppressModifyTracking = false
    private var dirty = false
    private var loadedManualCookieOrigin: String = ""
    private var loadedManualCookieValue: String = ""
    private var manualCookieBoundFieldOrigin: String = ""
    private var manualCookieBoundBaselineValue: String = ""
    private var manualCookieTypedForCurrentOrigin: Boolean = false
    private var loadedAccessKey: String = ""
    private var loadedAccessSecretValue: String = ""
    private var accessSecretBoundFieldKey: String = ""
    private var accessSecretBoundBaselineValue: String = ""
    private var accessSecretTypedForCurrentKey: Boolean = false

    init {
        component = panel {
            group("平台地址与 AK/SK 鉴权") {
                row("工作台地址：") {
                    cell(workbenchUrlField).align(AlignX.FILL).resizableColumn()
                }
                row("YMSCloud 地址：") {
                    cell(ymsCloudUrlField).align(AlignX.FILL).resizableColumn()
                }
                row("环境编码 (env)：") {
                    cell(envCodeField).align(AlignX.FILL).resizableColumn()
                    cell(testConnBtn)
                }
                row("AccessKey：") {
                    cell(accessKeyField).align(AlignX.FILL)
                }
                row("AccessSecret：") {
                    cell(accessSecretField).align(AlignX.FILL)
                }
            }

            group("本地 YMS 容器与联调路由") {
                row("YMS Home 目录：") {
                    cell(ymsHomeBrowseField).align(AlignX.FILL)
                }
                row("本地启动端口：") {
                    cell(serverPortField).align(AlignX.FILL)
                    label("YMS 版本：")
                    cell(ymsVersionField).align(AlignX.FILL)
                }
                row("绑定网卡 IP：") {
                    cell(bindAddressField).align(AlignX.FILL)
                    label("网卡匹配正则：")
                    cell(bindPatternField).align(AlignX.FILL)
                }
                row("外部联调 RDBGA：") {
                    cell(externalRdbgaField).align(AlignX.FILL)
                }
            }

            collapsibleGroup("制品仓库、联调 Chrome 与制盘高级配置", indent = false) {
                row("Maven 私服域名：") {
                    cell(mavenRepoDomainField).align(AlignX.FILL)
                }
                row("Maven 私服账号：") {
                    cell(mavenRepoUserField).align(AlignX.FILL)
                    label("密码：")
                    cell(mavenRepoPassField).align(AlignX.FILL)
                }
                row("前端 npm 私服源：") {
                    cell(npmRegistryField).align(AlignX.FILL)
                }
                row("Node 企业 CA：") {
                    cell(nodeExtraCaField).align(AlignX.FILL)
                }
                row("") {
                    cell(npmSkipSslCheck)
                }
                row("Node.js 目录：") {
                    cell(nodeDirBrowseField).align(AlignX.FILL)
                }
                row("YPR 平台地址：") {
                    cell(yprUrlField).align(AlignX.FILL)
                }
                row("制盘工具版本：") {
                    cell(yprCtlVersionField).align(AlignX.FILL)
                    label("YMS 插件版本：")
                    cell(ymsPluginVersionField).align(AlignX.FILL)
                }
                row("离线制盘 JAR：") {
                    cell(yprCtlCustomJarField).align(AlignX.FILL)
                }
                row("Chrome 路径：") {
                    cell(chromePathBrowseField).align(AlignX.FILL)
                }
                row("会话 Cookie 兜底：") {
                    cell(manualCookieField).align(AlignX.FILL).resizableColumn()
                    cell(clearAutoCookieBtn)
                }
                row("") {
                    cell(autoCookieStatusLabel)
                }
            }

            row {
                cell(statusLabel)
            }
        }

        installListeners()
        reset()
    }

    private fun installListeners() {
        val adapter = object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                if (!suppressModifyTracking) {
                    dirty = true
                }
            }
        }
        allTextComponents().forEach { it.document.addDocumentListener(adapter) }
        accessSecretField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                if (!suppressModifyTracking) {
                    accessSecretBoundFieldKey = accessKeyField.text.trim()
                    accessSecretTypedForCurrentKey = true
                }
            }
        })
        accessKeyField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                if (!suppressModifyTracking) {
                    val liveAk = accessKeyField.text.trim()
                    if (liveAk != accessSecretBoundFieldKey) {
                        // AccessKey changed -> reload the target AK's own stored secret (blank if unsaved)
                        // so a previous AK's secret loaded or typed in the form can NEVER overwrite another AK!
                        val existingForTarget = if (liveAk.isNotEmpty()) {
                            BipCredentialStore.getAccessSecretForKey(project, liveAk)
                        } else {
                            ""
                        }
                        suppressModifyTracking = true
                        try {
                            accessSecretField.text = existingForTarget
                        } finally {
                            suppressModifyTracking = false
                        }
                        accessSecretBoundFieldKey = liveAk
                        accessSecretBoundBaselineValue = existingForTarget
                        accessSecretTypedForCurrentKey = false
                    }
                }
            }
        })
        manualCookieField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                if (!suppressModifyTracking) {
                    manualCookieBoundFieldOrigin = BipEndpointResolver.normalizeOrigin(workbenchUrlField.text.trim()).lowercase()
                    manualCookieTypedForCurrentOrigin = true
                }
            }
        })
        workbenchUrlField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                if (!suppressModifyTracking) {
                    val liveOrigin = BipEndpointResolver.normalizeOrigin(workbenchUrlField.text.trim()).lowercase()
                    if (liveOrigin != manualCookieBoundFieldOrigin) {
                        // Workbench URL changed -> swap manualCookieField to the new origin's own stored cookie (usually blank)
                        // so any cookie loaded or typed while viewing the previous URL is never carried over to the new URL!
                        val existingForOrigin = BipCredentialStore.getManualSessionCookie(project, liveOrigin)
                        suppressModifyTracking = true
                        try {
                            manualCookieField.text = existingForOrigin
                        } finally {
                            suppressModifyTracking = false
                        }
                        manualCookieBoundFieldOrigin = liveOrigin
                        manualCookieBoundBaselineValue = existingForOrigin
                        manualCookieTypedForCurrentOrigin = false
                    }
                    refreshAutoCookieStatus()
                }
            }
        })
        npmSkipSslCheck.addActionListener {
            if (!suppressModifyTracking) {
                dirty = true
            }
        }

        testConnBtn.addActionListener {
            runConnectionTest()
        }
        clearAutoCookieBtn.addActionListener {
            BipCredentialStore.setAutoSessionCookie(project, "")
            refreshAutoCookieStatus()
            UapNotifications.showInlineBalloon(
                clearAutoCookieBtn,
                "已清空自动缓存的联调 Chrome 工作台会话 Cookie",
                MessageType.INFO
            )
        }
    }

    private fun allTextComponents(): List<JTextComponent> = listOf(
        workbenchUrlField,
        ymsCloudUrlField,
        yprUrlField,
        envCodeField,
        accessKeyField,
        accessSecretField,
        ymsHomeBrowseField.textField,
        ymsVersionField,
        ymsPluginVersionField,
        bindAddressField,
        bindPatternField,
        serverPortField,
        externalRdbgaField,
        mavenRepoDomainField,
        mavenRepoUserField,
        mavenRepoPassField,
        npmRegistryField,
        nodeExtraCaField.textField,
        nodeDirBrowseField.textField,
        chromePathBrowseField.textField,
        yprCtlVersionField,
        yprCtlCustomJarField.textField,
        manualCookieField
    )

    private fun runConnectionTest() {
        val wb = workbenchUrlField.text.trim()
        val cloud = ymsCloudUrlField.text.trim()
        val env = envCodeField.text.trim().ifBlank { "dev" }
        val ak = accessKeyField.text.trim()
        val sk = String(accessSecretField.password).trim()

        val targetOrigin = BipEndpointResolver.resolveYmsCloudOrigin(wb, cloud)
        if (targetOrigin.isBlank()) {
            UapNotifications.showInlineBalloon(workbenchUrlField, "请先填写工作台地址", MessageType.WARNING)
            return
        }
        if (ak.isBlank() || sk.isBlank()) {
            UapNotifications.showInlineBalloon(accessKeyField, "请填写 AccessKey 与 AccessSecret", MessageType.WARNING)
            return
        }

        val testUrl = BipEndpointResolver.buildIpNodeMappingUrl(targetOrigin, env)
        UapBackgroundTasks.runModalSafe(
            project = project,
            isDisposedCheck = { disposed },
            onUiPrepare = { testConnBtn.isEnabled = false },
            onUiRestore = { testConnBtn.isEnabled = true },
            backgroundWork = {
                val body = BipHttpClient.getWithAkSk(testUrl, ak, sk)
                val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
                val code = obj?.get("code")?.asInt
                val msg = obj?.get("message")?.asString.orEmpty()
                val count = obj?.getAsJsonObject("data")?.size() ?: 0
                if (code != null && code != 200) {
                    throw IllegalStateException("平台返回码 $code: ${msg.ifBlank { body.take(200) }}")
                }
                count
            },
            onSuccess = { nodeCount ->
                UapNotifications.showInlineBalloon(
                    testConnBtn,
                    "连接与 YYCToken 签名校验成功（环境 $env 共获取到 $nodeCount 个服务节点映射）",
                    MessageType.INFO
                )
            },
            onFailure = { err ->
                UapNotifications.showInlineBalloon(
                    testConnBtn,
                    "连接失败：${err.message ?: err.javaClass.simpleName}",
                    MessageType.ERROR
                )
            }
        )
    }

    fun isModified(): Boolean = dirty

    @Throws(ConfigurationException::class)
    fun apply() {
        // Phase 1: Validate ALL form inputs BEFORE mutating project settings, credentials, or sessions
        val portText = serverPortField.text.trim().ifBlank { BipProjectSettings.DEFAULT_SERVER_PORT.toString() }
        val parsedPort = portText.toIntOrNull()
        if (parsedPort == null || parsedPort !in 1..65535) {
            throw ConfigurationException("本地启动端口必须是 1~65535 之间的整数")
        }
        val candidateBindPattern = bindPatternField.text.trim()
        if (candidateBindPattern.isNotEmpty()) {
            runCatching { Regex(candidateBindPattern) }.onFailure {
                throw ConfigurationException("网卡匹配正则语法无效：${it.message}")
            }
        }

        val candidateWorkbenchUrl = workbenchUrlField.text.trim()
        val candidateYmsCloudUrl = ymsCloudUrlField.text.trim()
        val candidateYprUrl = yprUrlField.text.trim()
        val candidateEnvCode = envCodeField.text.trim().ifBlank { "dev" }
        val candidateAccessKey = accessKeyField.text.trim()
        val candidateAccessSecret = String(accessSecretField.password).trim()
        val candidateYmsHome = ymsHomeBrowseField.text.trim()
        val candidateYmsVersion = ymsVersionField.text.trim()
        val candidateYmsPluginVersion = ymsPluginVersionField.text.trim().ifBlank { "8.3.1-SNAPSHOT" }
        val candidateBindAddress = bindAddressField.text.trim()
        val candidateExternalRdbga = externalRdbgaField.text.trim()
        val candidateMavenRepoDomain = mavenRepoDomainField.text.trim()
        val candidateMavenRepoUser = mavenRepoUserField.text.trim()
        val candidateMavenRepoPass = String(mavenRepoPassField.password)
        val candidateNpmRegistry = npmRegistryField.text.trim()
        val candidateNodeExtraCa = nodeExtraCaField.text.trim()
        val candidateNpmSkipSsl = npmSkipSslCheck.isSelected
        val candidateNodeDir = nodeDirBrowseField.text.trim()
        val candidateChromePath = chromePathBrowseField.text.trim()
        val candidateYprCtlVersion = yprCtlVersionField.text.trim().ifBlank { BipProjectSettings.DEFAULT_YPR_CTL_VERSION }
        val candidateYprCtlCustomJar = yprCtlCustomJarField.text.trim()

        // Pre-validate and pre-render managed Maven settings XML BEFORE mutating project state or credentials
        val candidateEffectiveRepoDomain = BipProjectSettings.deriveEffectiveMavenRepoDomain(
            candidateMavenRepoDomain,
            BipEndpointResolver.normalizeOrigin(candidateWorkbenchUrl)
        )
        val preparedMavenUpdate = try {
            com.tanner.bip.deps.BipMavenSettingsService.prepareManagedSettingsUpdate(
                project = project,
                targetRepoDomain = candidateEffectiveRepoDomain,
                username = candidateMavenRepoUser,
                password = candidateMavenRepoPass
            )
        } catch (e: Exception) {
            throw ConfigurationException(e.message ?: "更新托管 Maven settings.xml 失败")
        }

        // Phase 2: Snapshot prior state/credentials and commit atomically with compensation on error
        val settings = BipProjectSettings.getInstance(project).state
        val previousState = settings.copy()
        val previousOrigin = BipEndpointResolver.normalizeOrigin(previousState.workbenchUrl).lowercase()
        val newOrigin = BipEndpointResolver.normalizeOrigin(candidateWorkbenchUrl).lowercase()
        val previousMavenCreds = BipCredentialStore.getMavenRepoCredentials(project)
        val previousDefaultAccessSecret = BipCredentialStore.getAccessSecret(project)
        val previousTargetAccessSecret = if (candidateAccessKey.isNotEmpty()) {
            BipCredentialStore.getAccessSecretForKey(project, candidateAccessKey)
        } else {
            ""
        }
        val previousAutoCookieSlot = BipCredentialStore.snapshotAutoSessionCookieSlot(project)
        val previousManualCookieSlot = BipCredentialStore.snapshotManualSessionCookieSlot(project)
        val prevLoadedAccessKey = loadedAccessKey
        val prevLoadedAccessSecretValue = loadedAccessSecretValue
        val prevAccessSecretBoundFieldKey = accessSecretBoundFieldKey
        val prevAccessSecretBoundBaselineValue = accessSecretBoundBaselineValue
        val prevAccessSecretTypedForCurrentKey = accessSecretTypedForCurrentKey
        val prevLoadedManualCookieOrigin = loadedManualCookieOrigin
        val prevLoadedManualCookieValue = loadedManualCookieValue
        val prevManualCookieBoundFieldOrigin = manualCookieBoundFieldOrigin
        val prevManualCookieBoundBaselineValue = manualCookieBoundBaselineValue
        val prevManualCookieTypedForCurrentOrigin = manualCookieTypedForCurrentOrigin
        val prevManualCookieFieldText = String(manualCookieField.password)
        val prevAccessSecretFieldText = String(accessSecretField.password)
        var mavenXmlCommitted = false

        try {
            if (preparedMavenUpdate != null) {
                mavenXmlCommitted = com.tanner.bip.deps.BipMavenSettingsService.commitPreparedManagedSettingsUpdate(preparedMavenUpdate)
            }

            settings.workbenchUrl = candidateWorkbenchUrl
            settings.ymsCloudUrl = candidateYmsCloudUrl
            settings.yprUrl = candidateYprUrl
            settings.envCode = candidateEnvCode
            settings.accessKey = candidateAccessKey
            settings.ymsHomePath = candidateYmsHome
            settings.ymsVersion = candidateYmsVersion
            settings.ymsModulePluginVersion = candidateYmsPluginVersion
            settings.serverBindAddress = candidateBindAddress
            settings.serverBindAddressPattern = candidateBindPattern
            settings.serverPort = parsedPort
            settings.externalRdbgaEntries = candidateExternalRdbga
            settings.mavenRepoDomain = candidateMavenRepoDomain
            settings.npmRegistryUrl = candidateNpmRegistry
            settings.nodeExtraCaCertsPath = candidateNodeExtraCa
            settings.npmSkipSslVerify = candidateNpmSkipSsl
            settings.nodeBinDirectoryPath = candidateNodeDir
            settings.chromeExecutablePath = candidateChromePath
            settings.yprCtlVersion = candidateYprCtlVersion
            settings.yprCtlCustomJarPath = candidateYprCtlCustomJar

            // Phase 3: Persist credentials and clean up obsolete sessions
            applyAccessSecretRespectingKeyChange(
                newAccessKey = settings.accessKey,
                candidateAccessSecret = candidateAccessSecret
            )
            BipCredentialStore.setMavenRepoCredentials(
                project,
                candidateMavenRepoUser,
                candidateMavenRepoPass
            )
            if (previousOrigin.isNotEmpty() && previousOrigin != newOrigin) {
                // Workbench platform origin changed -> purge cached auto session cookie from the old origin
                BipCredentialStore.setAutoSessionCookie(project, "")
            }
            applyManualCookieRespectingOriginChange(
                previousOrigin = previousOrigin,
                newOrigin = newOrigin,
                rawWorkbenchUrl = settings.workbenchUrl
            )
            refreshAutoCookieStatus()

            dirty = false
        } catch (t: Throwable) {
            if (mavenXmlCommitted) {
                com.tanner.bip.deps.BipMavenSettingsService.rollbackManagedSettingsUpdate(preparedMavenUpdate)
            }
            restoreStateFields(settings, previousState)
            runCatching {
                BipCredentialStore.setMavenRepoCredentials(
                    project,
                    previousMavenCreds?.first.orEmpty(),
                    previousMavenCreds?.second.orEmpty()
                )
            }
            runCatching {
                if (candidateAccessKey.isNotEmpty()) {
                    BipCredentialStore.setAccessSecretForKey(project, candidateAccessKey, previousTargetAccessSecret)
                }
                BipCredentialStore.setAccessSecret(project, previousState.accessKey, previousDefaultAccessSecret)
            }
            runCatching {
                BipCredentialStore.restoreAutoSessionCookieSlot(project, previousAutoCookieSlot)
                BipCredentialStore.restoreManualSessionCookieSlot(project, previousManualCookieSlot)
            }
            loadedAccessKey = prevLoadedAccessKey
            loadedAccessSecretValue = prevLoadedAccessSecretValue
            accessSecretBoundFieldKey = prevAccessSecretBoundFieldKey
            accessSecretBoundBaselineValue = prevAccessSecretBoundBaselineValue
            accessSecretTypedForCurrentKey = prevAccessSecretTypedForCurrentKey
            loadedManualCookieOrigin = prevLoadedManualCookieOrigin
            loadedManualCookieValue = prevLoadedManualCookieValue
            manualCookieBoundFieldOrigin = prevManualCookieBoundFieldOrigin
            manualCookieBoundBaselineValue = prevManualCookieBoundBaselineValue
            manualCookieTypedForCurrentOrigin = prevManualCookieTypedForCurrentOrigin
            suppressModifyTracking = true
            try {
                manualCookieField.text = prevManualCookieFieldText
                accessSecretField.text = prevAccessSecretFieldText
            } finally {
                suppressModifyTracking = false
            }
            if (t is ConfigurationException) {
                throw t
            }
            throw ConfigurationException(t.message ?: "保存 YonBIP 配置失败")
        }
    }

    private fun restoreStateFields(target: BipProjectSettings.State, snapshot: BipProjectSettings.State) {
        target.workbenchUrl = snapshot.workbenchUrl
        target.ymsCloudUrl = snapshot.ymsCloudUrl
        target.yprUrl = snapshot.yprUrl
        target.envCode = snapshot.envCode
        target.accessKey = snapshot.accessKey
        target.ymsHomePath = snapshot.ymsHomePath
        target.ymsVersion = snapshot.ymsVersion
        target.ymsModulePluginVersion = snapshot.ymsModulePluginVersion
        target.serverBindAddress = snapshot.serverBindAddress
        target.serverBindAddressPattern = snapshot.serverBindAddressPattern
        target.serverPort = snapshot.serverPort
        target.externalRdbgaEntries = snapshot.externalRdbgaEntries
        target.mavenRepoDomain = snapshot.mavenRepoDomain
        target.npmRegistryUrl = snapshot.npmRegistryUrl
        target.nodeExtraCaCertsPath = snapshot.nodeExtraCaCertsPath
        target.npmSkipSslVerify = snapshot.npmSkipSslVerify
        target.nodeBinDirectoryPath = snapshot.nodeBinDirectoryPath
        target.chromeExecutablePath = snapshot.chromeExecutablePath
        target.yprCtlVersion = snapshot.yprCtlVersion
        target.yprCtlCustomJarPath = snapshot.yprCtlCustomJarPath
    }

    /**
     * Prevents an unmodified (or edited-then-undone) manual session cookie from [previousOrigin] from ever being
     * re-bound to [newOrigin] when the user switches `workbenchUrl` and clicks Apply.
     */
    private fun applyManualCookieRespectingOriginChange(
        previousOrigin: String,
        newOrigin: String,
        rawWorkbenchUrl: String
    ) {
        val originChanged = loadedManualCookieOrigin != newOrigin ||
            (previousOrigin.isNotEmpty() && previousOrigin != newOrigin)
        val currentFieldCookie = String(manualCookieField.password).trim()

        val enteredSpecificallyForNewOrigin = manualCookieTypedForCurrentOrigin &&
            manualCookieBoundFieldOrigin == newOrigin &&
            currentFieldCookie != manualCookieBoundBaselineValue

        if (enteredSpecificallyForNewOrigin) {
            BipCredentialStore.setManualSessionCookie(
                project,
                currentFieldCookie,
                rawWorkbenchUrl
            )
            loadedManualCookieValue = currentFieldCookie
        } else if (originChanged) {
            val existingForNew = BipCredentialStore.getManualSessionCookie(project, newOrigin)
            suppressModifyTracking = true
            try {
                manualCookieField.text = existingForNew
            } finally {
                suppressModifyTracking = false
            }
            loadedManualCookieValue = existingForNew
        }
        loadedManualCookieOrigin = newOrigin
        manualCookieBoundFieldOrigin = newOrigin
        manualCookieBoundBaselineValue = loadedManualCookieValue
        manualCookieTypedForCurrentOrigin = false
    }

    /**
     * Prevents an unmodified (or previously loaded) AccessSecret belonging to [loadedAccessKey] from ever
     * overwriting another AK's existing secret when the user switches `accessKeyField` and clicks Apply.
     */
    private fun applyAccessSecretRespectingKeyChange(
        newAccessKey: String,
        candidateAccessSecret: String
    ) {
        val akChanged = loadedAccessKey != newAccessKey
        val editedSpecificallyForNewKey = accessSecretTypedForCurrentKey &&
            accessSecretBoundFieldKey == newAccessKey &&
            candidateAccessSecret != accessSecretBoundBaselineValue

        val resolvedSecret: String
        if (editedSpecificallyForNewKey) {
            BipCredentialStore.setAccessSecret(project, newAccessKey, candidateAccessSecret)
            resolvedSecret = candidateAccessSecret
        } else if (akChanged) {
            BipCredentialStore.bindDefaultAccessSecretToKey(project, newAccessKey)
            resolvedSecret = if (newAccessKey.isNotEmpty()) {
                BipCredentialStore.getAccessSecretForKey(project, newAccessKey)
            } else {
                ""
            }
            suppressModifyTracking = true
            try {
                accessSecretField.text = resolvedSecret
            } finally {
                suppressModifyTracking = false
            }
        } else {
            resolvedSecret = loadedAccessSecretValue
        }
        loadedAccessKey = newAccessKey
        loadedAccessSecretValue = resolvedSecret
        accessSecretBoundFieldKey = newAccessKey
        accessSecretBoundBaselineValue = resolvedSecret
        accessSecretTypedForCurrentKey = false
    }

    fun reset() {
        suppressModifyTracking = true
        try {
            val settings = BipProjectSettings.getInstance(project)
            val s = settings.state
            workbenchUrlField.text = s.workbenchUrl
            ymsCloudUrlField.text = s.ymsCloudUrl
            yprUrlField.text = s.yprUrl
            envCodeField.text = s.envCode.ifBlank { "dev" }
            val currentAk = s.accessKey.trim()
            val storedSecret = if (currentAk.isNotEmpty()) {
                BipCredentialStore.getAccessSecretForKey(project, currentAk)
            } else {
                BipCredentialStore.getAccessSecret(project)
            }
            accessKeyField.text = s.accessKey
            accessSecretField.text = storedSecret
            loadedAccessKey = currentAk
            loadedAccessSecretValue = storedSecret
            accessSecretBoundFieldKey = currentAk
            accessSecretBoundBaselineValue = storedSecret
            accessSecretTypedForCurrentKey = false
            ymsHomeBrowseField.text = s.ymsHomePath
            ymsVersionField.text = s.ymsVersion
            ymsPluginVersionField.text = s.ymsModulePluginVersion.ifBlank { "8.3.1-SNAPSHOT" }
            bindAddressField.text = s.serverBindAddress
            bindPatternField.text = s.serverBindAddressPattern
            serverPortField.text = s.serverPort.toString()
            externalRdbgaField.text = s.externalRdbgaEntries
            mavenRepoDomainField.text = s.mavenRepoDomain
            val repoCreds = BipCredentialStore.getMavenRepoCredentials(project)
            mavenRepoUserField.text = repoCreds?.first.orEmpty()
            mavenRepoPassField.text = repoCreds?.second.orEmpty()
            npmRegistryField.text = s.npmRegistryUrl
            nodeExtraCaField.text = s.nodeExtraCaCertsPath
            npmSkipSslCheck.isSelected = s.npmSkipSslVerify
            nodeDirBrowseField.text = s.nodeBinDirectoryPath
            chromePathBrowseField.text = s.chromeExecutablePath
            yprCtlVersionField.text = s.yprCtlVersion.ifBlank { BipProjectSettings.DEFAULT_YPR_CTL_VERSION }
            yprCtlCustomJarField.text = s.yprCtlCustomJarPath
            val currentOrigin = settings.effectiveWorkbenchOrigin()
            val normOrigin = BipEndpointResolver.normalizeOrigin(currentOrigin).lowercase()
            val storedManual = BipCredentialStore.getManualSessionCookie(project, currentOrigin)
            loadedManualCookieOrigin = normOrigin
            loadedManualCookieValue = storedManual
            manualCookieBoundFieldOrigin = normOrigin
            manualCookieBoundBaselineValue = storedManual
            manualCookieTypedForCurrentOrigin = false
            manualCookieField.text = storedManual
            refreshAutoCookieStatus()
            dirty = false
        } finally {
            suppressModifyTracking = false
        }
    }

    private fun refreshAutoCookieStatus() {
        val currentOrigin = workbenchUrlField.text.trim()
            .ifBlank { BipProjectSettings.getInstance(project).effectiveWorkbenchOrigin() }
        val hasAuto = BipCredentialStore.getAutoSessionCookie(project, currentOrigin).isNotBlank()
        clearAutoCookieBtn.isEnabled = hasAuto
        autoCookieStatusLabel.text = if (hasAuto) {
            "联调浏览器会话状态：已自动捕获工作台登录态 (yht_access_token)，关闭浏览器后仍可直接下载脚本"
        } else {
            "联调浏览器会话状态：暂未捕获（通过「打开联调工作台 (Chrome)」登录一次即可自动同步）"
        }
    }

    fun preferredFocusedComponent(): JComponent = workbenchUrlField

    override fun dispose() {
        disposed = true
    }
}
