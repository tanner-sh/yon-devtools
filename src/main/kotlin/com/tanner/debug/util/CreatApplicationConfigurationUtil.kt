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
    private const val serverClass = "ufmiddle.start.tomcat.StartDirectServer"
    private const val clientClass = "nc.starter.test.JStarter"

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
        val expectedMainClass = if (serverFlag) serverClass else clientClass
        if (existing != null) {
            val existingApplication = existing.configuration
            if (existingApplication !is ApplicationConfiguration
                || expectedMainClass != existingApplication.mainClassName
            ) {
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

    @Throws(BusinessException::class)
    private fun setConfiguration(
        project: Project, selectModule: Module,
        conf: ApplicationConfiguration,
        serverFlag: Boolean
    ) {
        //检查并设置nc home
        val environment: UapProjectEnvironment = UapProjectEnvironment.getInstance(project)
            ?: throw BusinessException("请先设置NC Home")
        val homePath: String? = environment.uapHomePath
        if (homePath == null || StringUtil.isEmptyOrSpaces(homePath)) {
            throw BusinessException("请先设置NC Home")
        }
        val propXml = PropXml()
        val filename = File(homePath).path + "/ierp/bin/prop.xml"
        val file = File(filename)
        if (!file.exists()) {
            throw BusinessException("file :prop.xml not exists!")
        }
        val languageLevel = LanguageLevelUtil.getEffectiveLanguageLevel(selectModule)
        val feature = languageLevel.toJavaVersion().feature
        if (serverFlag) {
            conf.mainClassName = serverClass
            val exModules: String? = environment.ex_modules
            conf.vmParameters = getDefalutsServerVMParameters(feature, exModules, homePath)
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
            conf.mainClassName = clientClass
            conf.vmParameters = getDefalutsClientVMParameters(feature, clientIp, clientPort)
        }
        conf.setModule(selectModule)
        conf.workingDirectory = homePath
        conf.shortenCommandLine = ShortenCommandLine.CLASSPATH_FILE
    }

    /**
     * 更新application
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
        for (settings in runManager.allSettings) {
            val conf = settings.configuration
            if (conf is ApplicationConfiguration
                && (serverClass == conf.mainClassName || clientClass == conf.mainClassName)
            ) {
                val module = conf.configurationModule.module
                if (module != null) {
                    setConfiguration(project, module, conf, serverClass == conf.mainClassName)
                }
            }
        }
    }

    private fun getDefalutsServerVMParameters(feature: Int, exModules: String?, homePath: String): String {
        val parameters = StringBuilder()
        parameters.append("-Dnc.exclude.modules=").append(exModules).append("\n")
        parameters.append("-Dnc.runMode=develop\n")
        appendVmProperty(parameters, "nc.server.location", homePath)
        appendVmProperty(parameters, "EJBConfigDir", "$homePath/ejbXMLs")
        appendVmProperty(parameters, "ExtServiceConfigDir", "$homePath/ejbXMLs")
        parameters.append("-Duap.hotwebs=").append("nccloud,fs,fbip").append("\n")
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
