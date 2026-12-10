package com.tanner.bip.deps.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.ui.MessageDialogBuilder
import com.tanner.abs.AbstractAnAction
import com.tanner.bip.deps.BipIdeaMavenBridge
import com.tanner.bip.deps.BipMavenRunner
import com.tanner.bip.deps.BipMavenSettingsService
import com.tanner.bip.deps.BipProcessConsoleRunner
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications
import java.nio.file.Paths
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile

class SyncBipBackendDepsAction : AbstractAnAction(), DumbAware {

    override fun doAction(event: AnActionEvent) {
        val project = event.project ?: return
        val basePath = project.basePath
        if (basePath.isNullOrBlank()) {
            UapNotifications.warn(project, "无法识别工程目录", "请先打开一个有效的项目目录")
            return
        }
        val existingSettings = Paths.get(basePath, BipMavenSettingsService.RELATIVE_SETTINGS_DIR, BipMavenSettingsService.SETTINGS_FILE_NAME)
        val overwrite = if (existingSettings.exists()) {
            MessageDialogBuilder.yesNo(
                "同步旗舰版 Maven 依赖",
                "检测到项目已存在 .yoncode/settings.xml，是否按当前旗舰版私服设置重新生成后再拉取依赖？（选择“否”将保留现有文件并直接拉取依赖）"
            ).yesText("重新生成并拉取").noText("保留现有并拉取").ask(project)
        } else {
            true
        }

        UapBackgroundTasks.run(
            project = project,
            title = "正在绑定旗舰版项目级 Maven 配置并同步后端依赖…",
            backgroundWork = {
                BipMavenSettingsService.ensureAndBindProjectMavenSettings(project, overwriteExisting = overwrite)
            },
            onSuccess = { settingsPath ->
                val rootDir = Paths.get(basePath)
                if (!BipIdeaMavenBridge.isMavenPluginActive() && rootDir.resolve("pom.xml").isRegularFile()) {
                    runCatching {
                        val cmd = BipMavenRunner.buildMavenCommandLine(
                            project = project,
                            workingDirectory = rootDir,
                            arguments = listOf("dependency:resolve", "-Dmaven.test.skip=true"),
                            explicitSettingsXml = settingsPath
                        )
                        BipProcessConsoleRunner.runInRunToolWindow(project, "YonBIP Maven Dependency Resolve", cmd)
                    }
                }
                UapNotifications.notifyFileExported(
                    project,
                    "旗舰版后端 Maven 配置已绑定",
                    "已绑定项目级 ${project.basePath?.let { Paths.get(it).relativize(settingsPath) } ?: settingsPath.fileName} 并触发 IDEA Maven 依赖与源码同步（未修改全局 ~/.m2/settings.xml）。",
                    settingsPath.toFile()
                )
            }
        )
    }
}
