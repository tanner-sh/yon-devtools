package com.tanner.debug.util

import com.intellij.execution.RunManager
import com.intellij.execution.ShortenCommandLine
import com.intellij.execution.application.ApplicationConfiguration
import com.intellij.execution.application.ApplicationConfigurationType
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.module.LanguageLevelUtil
import com.intellij.openapi.module.Module
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.tanner.base.BaseUtil
import com.tanner.base.BusinessException
import com.tanner.base.UapHomeProfileDetector
import com.tanner.base.UapProjectEnvironment
import com.tanner.prop.entity.ClusterInfo
import com.tanner.prop.entity.DomainInfo
import com.tanner.prop.entity.IpAndPort
import com.tanner.prop.entity.SingleServerInfo
import com.tanner.prop.xml.PropXml
import java.io.File

object CreatApplicationConfigurationUtil {

    const val DEFALUT_PORT: Int = 80
    const val DEFALUT_IP: String = "127.0.0.1"
    const val SERVER_CLASS: String = "ufmiddle.start.tomcat.StartDirectServer"
    const val SPRING_BOOT_SERVER_CLASS: String = "nccloud.FBIPApplication"
    const val CLIENT_CLASS: String = "nc.starter.test.JStarter"

    private const val serverClass = SERVER_CLASS
    private const val clientClass = CLIENT_CLASS

    @JvmStatic
    fun isManagedServerClass(mainClassName: String?): Boolean =
        mainClassName == SERVER_CLASS || mainClassName == SPRING_BOOT_SERVER_CLASS

    @JvmStatic
    fun isManagedUapMainClass(mainClassName: String?): Boolean =
        isManagedServerClass(mainClassName) || mainClassName == CLIENT_CLASS

    /**
     * 设置启动application
     *
     * @param event      event
     * @param serverFlag serverFlag
     */
    @JvmStatic
    @Throws(BusinessException::class)
    fun createApplicationConfiguration(event: AnActionEvent, serverFlag: Boolean) {
        var configName = if (serverFlag) " - server" else " - client"
        val project = BaseUtil.getProject(event)
        val runManager = RunManager.getInstance(project)
        //当前选择module（BaseUtil.getModule 在未选择模块时抛出 BusinessException("请选择模块")）
        val selectModule: Module = BaseUtil.getModule(event)
        configName = selectModule.name + configName
        val existing = runManager.findConfigurationByName(configName)
        if (existing != null) {
            val existingApplication = existing.configuration
            val matchesKind = existingApplication is ApplicationConfiguration && (
                (serverFlag && isManagedServerClass(existingApplication.mainClassName)) ||
                    (!serverFlag && clientClass == existingApplication.mainClassName)
                )
            if (!matchesKind) {
                throw BusinessException("已存在同名的非 UAP 运行配置: $configName")
            }
        }
        // 先完整创建新配置，验证成功后才替换旧配置。
        val newSettings = runManager.createConfiguration(configName, ApplicationConfigurationType::class.java)
        val conf = newSettings.configuration as ApplicationConfiguration
        setConfiguration(project, selectModule, conf, serverFlag)
        if (existing != null) {
            runManager.removeConfiguration(existing)
        }
        runManager.addConfiguration(newSettings)
        runManager.selectedConfiguration = newSettings
    }

    data class ManagedRunConfigSnapshot(
        val configuration: ApplicationConfiguration,
        val mainClassName: String?,
        val vmParameters: String?,
        val module: Module?,
        val workingDirectory: String?,
        val shortenCommandLine: ShortenCommandLine?
    )

    private data class ConfigurationPlan(
        val mainClassName: String,
        val vmParameters: String,
        val module: Module,
        val workingDirectory: String,
        val shortenCommandLine: ShortenCommandLine
    )

    @JvmStatic
    fun snapshotManagedRunConfigurations(project: Project?): List<ManagedRunConfigSnapshot> {
        if (project == null || project.isDisposed) return emptyList()
        val runManager = RunManager.getInstance(project)
        val snapshots = ArrayList<ManagedRunConfigSnapshot>()
        for (settings in runManager.allSettings) {
            val conf = settings.configuration
            if (conf is ApplicationConfiguration && isManagedUapMainClass(conf.mainClassName)) {
                snapshots.add(
                    ManagedRunConfigSnapshot(
                        configuration = conf,
                        mainClassName = conf.mainClassName,
                        vmParameters = conf.vmParameters,
                        module = conf.configurationModule.module,
                        workingDirectory = conf.workingDirectory,
                        shortenCommandLine = conf.shortenCommandLine
                    )
                )
            }
        }
        return snapshots
    }

    @JvmStatic
    fun restoreManagedRunConfigurations(snapshots: List<ManagedRunConfigSnapshot>) {
        for (snap in snapshots) {
            val conf = snap.configuration
            conf.mainClassName = snap.mainClassName
            conf.vmParameters = snap.vmParameters
            conf.setModule(snap.module)
            conf.workingDirectory = snap.workingDirectory
            conf.shortenCommandLine = snap.shortenCommandLine
        }
    }

    @Throws(BusinessException::class)
    private fun buildConfigurationPlan(
        project: Project,
        selectModule: Module,
        serverFlag: Boolean
    ): ConfigurationPlan {
        //检查并设置nc home
        val environment: UapProjectEnvironment = UapProjectEnvironment.getInstance(project)
            ?: throw BusinessException("请先设置NC Home")
        val homePath: String? = environment.uapHomePath
        if (homePath == null || StringUtil.isEmptyOrSpaces(homePath)) {
            throw BusinessException("请先设置NC Home")
        }
        val profile = UapHomeProfileDetector.detect(homePath)
        val languageLevel = LanguageLevelUtil.getEffectiveLanguageLevel(selectModule)
        val feature = languageLevel.toJavaVersion().feature
        if (profile != null && profile.isSpringBootLayout()) {
            if (!serverFlag) {
                throw BusinessException(
                    "当前 NC Home 为 FBIP Spring Boot 架构，不支持重量端客户端（$CLIENT_CLASS）运行配置。" +
                        "请先移除重量端运行配置，或切换回经典 Tomcat NC Home。"
                )
            }
            val appRoot = profile.effectiveAppRoot.toString()
            return ConfigurationPlan(
                mainClassName = SPRING_BOOT_SERVER_CLASS,
                vmParameters = getDefaultSpringBootServerVMParameters(feature, appRoot),
                module = selectModule,
                workingDirectory = appRoot,
                shortenCommandLine = ShortenCommandLine.CLASSPATH_FILE
            )
        }
        val propXml = PropXml()
        val filename = File(homePath).path + "/ierp/bin/prop.xml"
        val file = File(filename)
        if (!file.exists()) {
            throw BusinessException("file :prop.xml not exists!")
        }
        if (serverFlag) {
            val exModules: String? = environment.ex_modules
            val hotwebsValue = buildHotwebsPropertyValue(profile, environment.activeWebApp)
            return ConfigurationPlan(
                mainClassName = serverClass,
                vmParameters = getDefalutsServerVMParameters(feature, exModules, homePath, hotwebsValue),
                module = selectModule,
                workingDirectory = homePath,
                shortenCommandLine = ShortenCommandLine.CLASSPATH_FILE
            )
        } else {
            // ip和端口号读取home中的，没有就取默认值127.0.0.1:80
            var ipAndPort = IpAndPort()
            ipAndPort.address = DEFALUT_IP
            ipAndPort.port = DEFALUT_PORT
            try {
                val domainInfo: DomainInfo? = propXml.loadPropInfo(file).domain
                var serverInfo: SingleServerInfo? = domainInfo?.server
                //如果severInfo拿不到，尝试判断是集群配置，获取主服务配置
                if (serverInfo == null) {
                    val clusterInfo: ClusterInfo? = domainInfo?.cluster
                    if (clusterInfo != null) {
                        serverInfo = clusterInfo.mgr
                    }
                }
                if (serverInfo != null) {
                    // 优先http，然后是https，然后是ajp
                    val http: Array<IpAndPort>? = serverInfo.http
                    val https: Array<IpAndPort>? = serverInfo.https
                    val ajp: Array<IpAndPort>? = serverInfo.ajp
                    if (!http.isNullOrEmpty()) {
                        ipAndPort = http[0]
                    } else if (!https.isNullOrEmpty()) {
                        ipAndPort = https[0]
                    } else if (!ajp.isNullOrEmpty()) {
                        ipAndPort = ajp[0]
                    }
                }
            } catch (e: Exception) {
                throw BusinessException("please check the file :prop.xml\n" + e.message)
            }
            //本地调试移动用127.0.0.1
            ipAndPort.address = DEFALUT_IP
            val address: String? = ipAndPort.address
            val clientIp = if (address == null || StringUtil.isEmptyOrSpaces(address)) DEFALUT_IP else address
            val clientPort = (ipAndPort.port ?: DEFALUT_PORT).toString()
            return ConfigurationPlan(
                mainClassName = clientClass,
                vmParameters = getDefalutsClientVMParameters(feature, clientIp, clientPort),
                module = selectModule,
                workingDirectory = homePath,
                shortenCommandLine = ShortenCommandLine.CLASSPATH_FILE
            )
        }
    }

    private fun applyPlan(conf: ApplicationConfiguration, plan: ConfigurationPlan) {
        conf.mainClassName = plan.mainClassName
        conf.vmParameters = plan.vmParameters
        conf.setModule(plan.module)
        conf.workingDirectory = plan.workingDirectory
        conf.shortenCommandLine = plan.shortenCommandLine
    }

    @Throws(BusinessException::class)
    private fun setConfiguration(
        project: Project, selectModule: Module,
        conf: ApplicationConfiguration,
        serverFlag: Boolean
    ) {
        val plan = buildConfigurationPlan(project, selectModule, serverFlag)
        applyPlan(conf, plan)
    }

    /**
     * 原子更新项目内所有受管 UAP 运行配置：先全部构建并校验计划，全部通过后再统一提交；
     * 任何单项失败（例如重量端配置不兼容 Spring Boot Home 或缺失 prop.xml）均不修改已有运行配置。
     *
     * @throws BusinessException BusinessException
     */
    @JvmStatic
    @Throws(BusinessException::class)
    fun update(project: Project?) {
        // 无项目上下文（例如无项目打开配置对话框）时不存在可更新的运行配置
        if (project == null) {
            return
        }
        val runManager = RunManager.getInstance(project)
        val targets = ArrayList<Pair<ApplicationConfiguration, ConfigurationPlan>>()
        for (settings in runManager.allSettings) {
            val conf = settings.configuration
            if (conf is ApplicationConfiguration
                && isManagedUapMainClass(conf.mainClassName)
            ) {
                val module = conf.configurationModule.module
                if (module != null) {
                    val plan = buildConfigurationPlan(project, module, isManagedServerClass(conf.mainClassName))
                    targets.add(conf to plan)
                }
            }
        }
        if (targets.isEmpty()) {
            return
        }
        val snapshots = snapshotManagedRunConfigurations(project)
        try {
            for ((conf, plan) in targets) {
                applyPlan(conf, plan)
            }
        } catch (t: Throwable) {
            restoreManagedRunConfigurations(snapshots)
            throw t
        }
    }

    @JvmStatic
    fun buildHotwebsPropertyValue(
        profile: UapHomeProfileDetector.UapHomeProfile?,
        configuredActiveWebApp: String?
    ): String {
        if (profile == null || profile.webApps.isEmpty()) {
            return "nccloud,fs,fbip"
        }
        val apps = LinkedHashSet<String>()
        val active = profile.resolveActiveWebAppName(configuredActiveWebApp)
        if (active.isNotEmpty()) {
            apps.add(active)
        }
        if (profile.webApps.any { it.name == "fs" }) {
            apps.add("fs")
        }
        return if (apps.isNotEmpty()) apps.joinToString(",") else "nccloud,fs,fbip"
    }

    private fun getDefalutsServerVMParameters(
        feature: Int,
        exModules: String?,
        homePath: String,
        hotwebsValue: String = "nccloud,fs,fbip"
    ): String {
        val parameters = StringBuilder()
        parameters.append("-Dnc.exclude.modules=").append(exModules).append("\n")
        parameters.append("-Dnc.runMode=develop\n")
        appendVmProperty(parameters, "nc.server.location", homePath)
        appendVmProperty(parameters, "EJBConfigDir", "$homePath/ejbXMLs")
        appendVmProperty(parameters, "ExtServiceConfigDir", "$homePath/ejbXMLs")
        parameters.append("-Duap.hotwebs=").append(hotwebsValue).append("\n")
        parameters.append("-Duap.disable.codescan=false\n")
        appendVmProperty(parameters, "org.owasp.esapi.resources", "$homePath/ierp/bin/esapi")
        parameters.append("-Dfile.encoding=").append("GB2312").append("\n") // 默认编码
        parameters.append("-Duser.timezone=").append("GMT+8").append("\n") // 默认时区
        if (feature >= 8) {//jdk8以上
            parameters.append("-Xmx1024m\n")
            parameters.append("-XX:MetaspaceSize=128m\n")
            parameters.append("-XX:MaxMetaspaceSize=512m\n")
        } else {
            parameters.append("-Xms512m\n")
            parameters.append("-Xmx1024m\n")
            parameters.append("-XX:MaxPermSize=128m\n")
        }
        return parameters.toString()
    }

    private fun getDefaultSpringBootServerVMParameters(feature: Int, appRoot: String): String {
        val parameters = StringBuilder()
        parameters.append("-Dnc.runMode=develop\n")
        appendVmProperty(parameters, "nc.server.location", appRoot)
        parameters.append("-Dfile.encoding=UTF-8\n")
        parameters.append("-Duser.timezone=GMT+8\n")
        if (feature >= 8) {
            parameters.append("-Xmx2048m\n")
            parameters.append("-XX:MetaspaceSize=256m\n")
            parameters.append("-XX:MaxMetaspaceSize=512m\n")
        } else {
            parameters.append("-Xms512m\n")
            parameters.append("-Xmx1024m\n")
        }
        return parameters.toString()
    }

    @JvmStatic
    fun appendVmProperty(parameters: StringBuilder, name: String, value: String?) {
        parameters.append("-D").append(name).append("=\"")
            .append((value ?: "").replace("\"", "\\\""))
            .append("\"\n")
    }

    private fun getDefalutsClientVMParameters(feature: Int, clientIp: String, clientPort: String): String {
        val parameters = StringBuilder()
        parameters.append("-Dnc.runMode=develop\n")
        parameters.append("-Dnc.jstart.server=").append(clientIp).append("\n")
        parameters.append("-Dnc.jstart.port=").append(clientPort).append("\n")
        parameters.append("-Xmx768m\n")
        if (feature < 8) {
            parameters.append("-XX:MaxPermSize=256m\n")
        }
        parameters.append("-Dnc.fi.autogenfile=N\n")
        return parameters.toString()
    }

}
