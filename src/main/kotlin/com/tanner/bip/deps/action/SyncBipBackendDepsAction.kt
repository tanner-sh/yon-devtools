package com.tanner.bip.deps.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.ui.Messages
import com.tanner.abs.AbstractAnAction
import com.tanner.bip.deps.BipIdeaMavenBridge
import com.tanner.bip.deps.BipMavenRunner
import com.tanner.bip.deps.BipMavenSettingsService
import com.tanner.bip.deps.BipProcessConsoleRunner
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.isRegularFile

class SyncBipBackendDepsAction : AbstractAnAction(), DumbAware {

    private enum class SettingsChoice {
        USE_ROOT_SETTINGS,
        KEEP_YONCODE_SETTINGS,
        REGENERATE_YONCODE_SETTINGS,
        CANCEL
    }

    override fun doAction(event: AnActionEvent) {
        val project = event.project ?: return
        val basePath = project.basePath
        if (basePath.isNullOrBlank()) {
            UapNotifications.warn(project, "无法识别工程目录", "请先打开一个有效的项目目录")
            return
        }
        val rootDir = Paths.get(basePath)
        val rootSettings = rootDir.resolve(BipMavenSettingsService.SETTINGS_FILE_NAME)
        val yoncodeSettings = rootDir.resolve(BipMavenSettingsService.RELATIVE_SETTINGS_DIR)
            .resolve(BipMavenSettingsService.SETTINGS_FILE_NAME)

        val choice = promptSettingsChoice(project, rootSettings, yoncodeSettings)
        if (choice == SettingsChoice.CANCEL) {
            return
        }

        UapBackgroundTasks.run(
            project = project,
            title = "正在扫描后端 Maven 工程并触发依赖同步…",
            backgroundWork = {
                val targetSettings: Path = when (choice) {
                    SettingsChoice.USE_ROOT_SETTINGS -> rootSettings
                    SettingsChoice.KEEP_YONCODE_SETTINGS ->
                        BipMavenSettingsService.ensureYoncodeSettingsXml(project, overwrite = false)
                    SettingsChoice.REGENERATE_YONCODE_SETTINGS ->
                        BipMavenSettingsService.ensureYoncodeSettingsXml(project, overwrite = true)
                    SettingsChoice.CANCEL -> return@run null
                }
                val rootPoms = BipMavenSettingsService.discoverRootPomFiles(rootDir)
                val outcome = BipIdeaMavenBridge.bindProjectSettingsAndSync(
                    project = project,
                    settingsXml = targetSettings,
                    downloadSources = true,
                    rootPomPaths = rootPoms
                )
                targetSettings to outcome
            },
            onSuccess = { pair ->
                if (pair == null) return@run
                val (settingsPath, outcome) = pair
                val relSettings = runCatching { rootDir.relativize(settingsPath).toString() }
                    .getOrDefault(settingsPath.fileName.toString())

                if (outcome.discoveredRootPoms.isEmpty()) {
                    UapNotifications.warn(
                        project,
                        "未扫描到后端 Maven 工程",
                        "已绑定 $relSettings，但在工作区及子目录下未找到 pom.xml"
                    )
                    return@run
                }

                val pomLabels = outcome.discoveredRootPoms.joinToString(", ") { pom ->
                    runCatching { rootDir.relativize(pom).toString() }.getOrDefault(pom.toString())
                }

                if (!outcome.mavenPluginActive) {
                    for (pom in outcome.discoveredRootPoms) {
                        runCatching {
                            val cmd = BipMavenRunner.buildMavenCommandLine(
                                project = project,
                                workingDirectory = pom.parent,
                                arguments = listOf("dependency:resolve", "-Dmaven.test.skip=true"),
                                explicitSettingsXml = settingsPath
                            )
                            BipProcessConsoleRunner.runInRunToolWindow(
                                project,
                                "YonBIP Maven Resolve (${pom.parent.fileName})",
                                cmd
                            )
                        }
                    }
                }

                val actionNote = if (outcome.newlyRegisteredCount > 0) {
                    "已自动导入 ${outcome.newlyRegisteredCount} 个后端 Maven 根工程 ($pomLabels)，请在底部「构建 (Build)」窗口查看同步进度。"
                } else {
                    "已触发后端 Maven 工程 ($pomLabels) 依赖与源码刷新，请在底部「构建 (Build)」窗口查看同步进度。"
                }

                UapNotifications.notifyFileExported(
                    project,
                    "旗舰版后端 Maven 同步已启动 ($relSettings)",
                    actionNote,
                    settingsPath.toFile()
                )
            }
        )
    }

    private fun promptSettingsChoice(
        project: com.intellij.openapi.project.Project,
        rootSettings: Path,
        yoncodeSettings: Path
    ): SettingsChoice {
        val hasRoot = rootSettings.isRegularFile()
        val hasYoncode = yoncodeSettings.isRegularFile()

        if (hasRoot) {
            val idx = Messages.showDialog(
                project,
                "检测到工程根目录下已存在 settings.xml。请选择本次 Maven 同步要绑定的配置文件（均仅作用于当前项目，不会修改全局 ~/.m2/settings.xml）：",
                "同步旗舰版后端 Maven 依赖",
                arrayOf("使用根目录 settings.xml", "生成并绑定 .yoncode/settings.xml", "取消"),
                0,
                Messages.getQuestionIcon()
            )
            return when (idx) {
                0 -> SettingsChoice.USE_ROOT_SETTINGS
                1 -> SettingsChoice.REGENERATE_YONCODE_SETTINGS
                else -> SettingsChoice.CANCEL
            }
        }

        if (hasYoncode) {
            val regenerate = MessageDialogBuilder.yesNo(
                "同步旗舰版后端 Maven 依赖",
                "检测到项目已存在 .yoncode/settings.xml，是否按当前旗舰版私服设置重新生成后再拉取依赖？（选择“保留现有并拉取”将直接使用现有文件）"
            ).yesText("重新生成并拉取").noText("保留现有并拉取").ask(project)
            return if (regenerate) {
                SettingsChoice.REGENERATE_YONCODE_SETTINGS
            } else {
                SettingsChoice.KEEP_YONCODE_SETTINGS
            }
        }

        return SettingsChoice.REGENERATE_YONCODE_SETTINGS
    }
}
