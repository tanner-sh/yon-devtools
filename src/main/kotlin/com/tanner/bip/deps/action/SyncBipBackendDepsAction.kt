package com.tanner.bip.deps.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.ui.Messages
import com.tanner.abs.AbstractAnAction
import com.tanner.base.YonDevToolsPaths
import com.tanner.bip.config.BipProjectSdkHelper
import com.tanner.bip.deps.BipIdeaMavenBridge
import com.tanner.bip.deps.BipMavenRunner
import com.tanner.bip.deps.BipMavenSettingsService
import com.tanner.bip.deps.BipProcessConsoleRunner
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.isRegularFile

class SyncBipBackendDepsAction : AbstractAnAction(), DumbAware {

    private enum class SettingsChoice {
        USE_ROOT_SETTINGS,
        KEEP_MANAGED_SETTINGS,
        REGENERATE_MANAGED_SETTINGS,
        CANCEL
    }

    override fun doAction(event: AnActionEvent) {
        val project = event.project ?: return
        val basePath = project.basePath
        if (basePath.isNullOrBlank()) {
            UapNotifications.warn(project, "无法识别工程目录", "请先打开一个有效的项目目录")
            return
        }
        if (!BipProjectSdkHelper.ensureCompatibleProjectSdkOnEdt(project)) {
            return
        }
        val rootDir = Paths.get(basePath)
        val rootSettings = rootDir.resolve(BipMavenSettingsService.SETTINGS_FILE_NAME)
        val managedSettings = YonDevToolsPaths.projectMavenSettingsPath(rootDir)
        val legacySettings = YonDevToolsPaths.legacyYoncodeSettingsPath(rootDir)
        val recommendedDomain = BipMavenSettingsService.resolveRecommendedMavenRepoDomain(project)

        val choice = promptSettingsChoice(project, rootSettings, managedSettings, legacySettings, recommendedDomain)
        if (choice == SettingsChoice.CANCEL) {
            return
        }

        UapBackgroundTasks.run(
            project = project,
            title = "正在清理失败缓存、绑定私服配置并触发后端 Maven 依赖同步…",
            backgroundWork = {
                var strippedForeignRepo: String? = null
                val adjustmentNotes = mutableListOf<String>()
                val targetSettings: Path = when (choice) {
                    SettingsChoice.USE_ROOT_SETTINGS -> {
                        val sanitized = BipMavenSettingsService.prepareUsableRootSettingsXml(rootSettings, managedSettings)
                        strippedForeignRepo = sanitized.strippedForeignLocalRepo
                        if (sanitized.injectedHttpUnblockMirror) {
                            adjustmentNotes.add("注入 HTTP 私服放行规则 (<blocked>false</blocked>)")
                        }
                        if (sanitized.injectedYonyouPublicFallback) {
                            adjustmentNotes.add("补充用友公网 Maven 兜底源")
                        }
                        if (sanitized.upgradedSchemaTo120) {
                            adjustmentNotes.add("升级 XML Schema 至 1.2.0（消除编辑器 <blocked> 标红）")
                        }
                        sanitized.effectiveSettingsPath
                    }
                    SettingsChoice.KEEP_MANAGED_SETTINGS -> {
                        val existedBefore = managedSettings.isRegularFile()
                        val hadLegacy100Before = existedBefore && runCatching {
                            val txt = Files.readString(managedSettings, StandardCharsets.UTF_8)
                            txt.contains("SETTINGS/1.0.0") && txt.contains("<blocked>")
                        }.getOrDefault(false)
                        val path = BipMavenSettingsService.ensureManagedSettingsXml(project, overwrite = false)
                        if (!existedBefore && legacySettings.isRegularFile()) {
                            adjustmentNotes.add("已从 .yoncode/settings.xml 迁移并升级至 Maven 1.2.0 Schema")
                        } else if (hadLegacy100Before) {
                            adjustmentNotes.add("已自动升级 settings.xml Schema 至 1.2.0（消除编辑器 <blocked> 标红）")
                        }
                        path
                    }
                    SettingsChoice.REGENERATE_MANAGED_SETTINGS -> {
                        if (recommendedDomain.startsWith("http://", ignoreCase = true)) {
                            adjustmentNotes.add("已按 Maven 1.2.0 Schema 写入 HTTP 私服放行规则与公网兜底源")
                        }
                        BipMavenSettingsService.ensureManagedSettingsXml(project, overwrite = true)
                    }
                    SettingsChoice.CANCEL -> return@run null
                }

                val localRepo = BipMavenRunner.resolveLocalMavenRepository(project)
                val purgedCount = BipMavenSettingsService.purgeYonyouLastUpdatedCache(localRepo)

                val rootPoms = BipMavenSettingsService.discoverRootPomFiles(rootDir)
                val outcome = BipIdeaMavenBridge.bindProjectSettingsAndSync(
                    project = project,
                    settingsXml = targetSettings,
                    downloadSources = true,
                    rootPomPaths = rootPoms
                )
                SyncTaskSummary(targetSettings, outcome, strippedForeignRepo, purgedCount, adjustmentNotes)
            },
            onSuccess = { summary ->
                if (summary == null) return@run
                val settingsPath = summary.settingsPath
                val outcome = summary.outcome
                val relSettings = runCatching { rootDir.relativize(settingsPath).toString() }
                    .getOrDefault(settingsPath.fileName.toString())

                if (!summary.strippedForeignLocalRepo.isNullOrBlank()) {
                    UapNotifications.info(
                        project,
                        "已自动修正不可写的 localRepository 路径",
                        "根目录 settings.xml 中原配置的 ${summary.strippedForeignLocalRepo} 在本机不可写，已自动克隆到 $relSettings 并改用本机默认仓库（未改动原文件）。"
                    )
                }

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
                                arguments = listOf("-U", "dependency:resolve", "-Dmaven.test.skip=true"),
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

                val cacheNote = if (summary.purgedCacheFiles > 0) "（已清理 ${summary.purgedCacheFiles} 个旧失败缓存）" else ""
                val adjustHint = if (summary.adjustmentNotes.isNotEmpty()) {
                    "\n配置自动适配：${summary.adjustmentNotes.joinToString("；")}。"
                } else {
                    ""
                }
                val actionNote = if (outcome.newlyRegisteredCount > 0) {
                    "已自动导入 ${outcome.newlyRegisteredCount} 个后端 Maven 根工程 ($pomLabels)$cacheNote，请在底部「构建 (Build)」窗口查看同步进度。$adjustHint"
                } else {
                    "已强制刷新 (-U) 后端 Maven 工程 ($pomLabels) 依赖与源码$cacheNote，请在底部「构建 (Build)」窗口查看同步进度。$adjustHint"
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

    private data class SyncTaskSummary(
        val settingsPath: Path,
        val outcome: BipIdeaMavenBridge.MavenSyncOutcome,
        val strippedForeignLocalRepo: String?,
        val purgedCacheFiles: Int,
        val adjustmentNotes: List<String> = emptyList()
    )

    private fun promptSettingsChoice(
        project: com.intellij.openapi.project.Project,
        rootSettings: Path,
        managedSettings: Path,
        legacySettings: Path,
        recommendedDomain: String
    ): SettingsChoice {
        val relLabel = BipMavenSettingsService.RELATIVE_SETTINGS_PATH
        if (rootSettings.isRegularFile()) {
            val idx = Messages.showDialog(
                project,
                "检测到工程根目录下已存在 settings.xml。\n" +
                    "• 选择「使用根目录 settings.xml」将自动克隆到 $relLabel 并补齐 HTTP 私服放行规则、公网兜底源及 Maven 1.2.0 Schema（不改动原 git 文件）；\n" +
                    "• 选择「生成 $relLabel」将使用当前推导的私服地址 ($recommendedDomain/artifactory/repository/) 全新生成。",
                "同步旗舰版后端 Maven 依赖",
                arrayOf("使用根目录 settings.xml", "生成 $relLabel ($recommendedDomain)", "取消"),
                0,
                Messages.getQuestionIcon()
            )
            return when (idx) {
                0 -> SettingsChoice.USE_ROOT_SETTINGS
                1 -> SettingsChoice.REGENERATE_MANAGED_SETTINGS
                else -> SettingsChoice.CANCEL
            }
        }

        val existingCandidate = when {
            managedSettings.isRegularFile() -> managedSettings
            legacySettings.isRegularFile() -> legacySettings
            else -> null
        }
        if (existingCandidate != null) {
            val existingDomain = BipMavenSettingsService.extractRepoDomainFromSettingsXml(
                runCatching { Files.readString(existingCandidate, StandardCharsets.UTF_8) }.getOrNull()
            )
            val candidateLabel = if (existingCandidate == legacySettings) ".yoncode/settings.xml（将迁移至 $relLabel）" else relLabel
            val msg = if (!existingDomain.isNullOrBlank() && existingDomain != recommendedDomain) {
                "检测到当前 $candidateLabel 中的私服为 $existingDomain，与当前环境推导的私服 $recommendedDomain 不一致，建议重新生成后再拉取依赖："
            } else {
                "检测到项目已存在 $candidateLabel ($recommendedDomain)，是否重新生成后再拉取依赖？"
            }
            val regenerate = MessageDialogBuilder.yesNo("同步旗舰版后端 Maven 依赖", msg)
                .yesText("重新生成并拉取")
                .noText("保留现有并拉取")
                .ask(project)
            return if (regenerate) {
                SettingsChoice.REGENERATE_MANAGED_SETTINGS
            } else {
                SettingsChoice.KEEP_MANAGED_SETTINGS
            }
        }

        return SettingsChoice.REGENERATE_MANAGED_SETTINGS
    }
}
