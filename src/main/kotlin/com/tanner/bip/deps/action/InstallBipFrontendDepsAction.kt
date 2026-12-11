package com.tanner.bip.deps.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.tanner.abs.AbstractAnAction
import com.tanner.bip.deps.BipFrontendDepsService
import com.tanner.bip.deps.BipFrontendProjectScanner
import com.tanner.bip.deps.BipProcessConsoleRunner
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications
import java.nio.file.Paths

class InstallBipFrontendDepsAction : AbstractAnAction(), DumbAware {

    enum class QueueContinuationDecision {
        ADVANCE,
        ABORT_STOPPED,
        ABORT_DETACHED,
        ABORT_FAILED
    }

    companion object {
        @JvmStatic
        fun decideQueueContinuation(outcome: BipProcessConsoleRunner.ProcessRunOutcome): QueueContinuationDecision =
            when (outcome.terminationKind) {
                BipProcessConsoleRunner.TerminationKind.STOPPED -> QueueContinuationDecision.ABORT_STOPPED
                BipProcessConsoleRunner.TerminationKind.DETACHED -> QueueContinuationDecision.ABORT_DETACHED
                BipProcessConsoleRunner.TerminationKind.NORMAL ->
                    if (outcome.exitCode == 0) {
                        QueueContinuationDecision.ADVANCE
                    } else {
                        QueueContinuationDecision.ABORT_FAILED
                    }
            }
    }

    private sealed class InstallChoice(val label: String) {
        class Single(val info: BipFrontendProjectScanner.FeProjectInfo, label: String) : InstallChoice(label)
        class All(val all: List<BipFrontendProjectScanner.FeProjectInfo>) :
            InstallChoice("全部前端工程（共 ${all.size} 个）")

        override fun toString(): String = label
    }

    override fun doAction(event: AnActionEvent) {
        val project = event.project ?: return
        val basePath = project.basePath ?: return
        val workspaceRoot = Paths.get(basePath)

        UapBackgroundTasks.run(
            project = project,
            title = "正在扫描工作区前端工程并探测可用 npm 源…",
            backgroundWork = {
                val feProjects = BipFrontendProjectScanner.scanWorkspace(workspaceRoot)
                val registryPlan = if (feProjects.isNotEmpty()) {
                    BipFrontendDepsService.resolveNpmRegistryPlan(project)
                } else {
                    null
                }
                feProjects to registryPlan
            },
            onSuccess = { (feProjects, registryPlan) ->
                if (feProjects.isEmpty()) {
                    UapNotifications.warn(project, "未发现前端工程", "当前工作区下未扫描到包含 package.json 的前端工程")
                    return@run
                }
                val plan = registryPlan ?: BipFrontendDepsService.ResolvedNpmRegistryPlan(
                    primaryRegistry = com.tanner.bip.config.BipProjectSettings.DEFAULT_NPM_REGISTRY_URL,
                    sourceReason = BipFrontendDepsService.RegistrySourceReason.PUBLIC_CLOUD_DEFAULT
                )
                if (feProjects.size == 1) {
                    notifyRegistrySelectionAndLaunch(project, feProjects, plan)
                    return@run
                }
                val choices = buildList {
                    add(InstallChoice.All(feProjects))
                    feProjects.forEach { add(InstallChoice.Single(it, it.displayLabel(workspaceRoot))) }
                }
                JBPopupFactory.getInstance()
                    .createPopupChooserBuilder(choices)
                    .setTitle("选择要安装依赖的 YonBIP 前端工程")
                    .setItemChosenCallback { chosen ->
                        when (chosen) {
                            is InstallChoice.All -> notifyRegistrySelectionAndLaunch(project, chosen.all, plan)
                            is InstallChoice.Single -> notifyRegistrySelectionAndLaunch(project, listOf(chosen.info), plan)
                        }
                    }
                    .createPopup()
                    .showCenteredInCurrentWindow(project)
            }
        )
    }

    private fun notifyRegistrySelectionAndLaunch(
        project: Project,
        selectedProjects: List<BipFrontendProjectScanner.FeProjectInfo>,
        plan: BipFrontendDepsService.ResolvedNpmRegistryPlan
    ) {
        when (plan.sourceReason) {
            BipFrontendDepsService.RegistrySourceReason.PUBLIC_YONYOU_REACHABLE -> {
                UapNotifications.info(
                    project,
                    "已自动选用用友官方全量前端源",
                    "探测到公网 repo.yyrd.com 可达，已通过 --registry 隔离注入 ${plan.primaryRegistry}（不污染工程 Git .npmrc，避免私有云镜像缺包 404）。"
                )
            }
            BipFrontendDepsService.RegistrySourceReason.PRIVATE_INTRANET_FALLBACK -> {
                UapNotifications.info(
                    project,
                    "已切换至内网私有云前端源",
                    "未连通公网 repo.yyrd.com，已通过 --registry 自动注入私有云镜像源：${plan.primaryRegistry}"
                )
            }
            else -> Unit
        }
        launchInstallQueue(project, selectedProjects, plan)
    }

    private fun launchInstallQueue(
        project: Project,
        queue: List<BipFrontendProjectScanner.FeProjectInfo>,
        plan: BipFrontendDepsService.ResolvedNpmRegistryPlan,
        index: Int = 0
    ) {
        if (index >= queue.size || project.isDisposed) {
            return
        }
        val current = queue[index]
        try {
            BipFrontendDepsService.installFrontendProjectInConsoleWithOutcome(project, current, plan) { outcome ->
                when (decideQueueContinuation(outcome)) {
                    QueueContinuationDecision.ADVANCE -> {
                        if (index + 1 < queue.size) {
                            launchInstallQueue(project, queue, plan, index + 1)
                        } else {
                            UapNotifications.info(
                                project,
                                "前端依赖安装完成",
                                "已完成 ${queue.size} 个前端工程的 npm 依赖安装（未改动工程 .npmrc 文件）"
                            )
                        }
                    }
                    QueueContinuationDecision.ABORT_STOPPED -> {
                        UapNotifications.warn(
                            project,
                            "前端依赖安装已停止 (${current.name})",
                            "已手动停止当前安装任务，后续安装队列已取消"
                        )
                    }
                    QueueContinuationDecision.ABORT_DETACHED -> {
                        UapNotifications.warn(
                            project,
                            "前端依赖安装已分离 (${current.name})",
                            "当前安装进程已从控制台分离，后续安装队列已中止"
                        )
                    }
                    QueueContinuationDecision.ABORT_FAILED -> {
                        UapNotifications.error(
                            project,
                            "前端依赖安装失败 (${current.name})",
                            "npm install 退出码：${outcome.exitCode}，请查看底部 Run 控制台输出"
                        )
                    }
                }
            }
        } catch (e: Exception) {
            UapNotifications.error(project, "启动前端依赖安装失败", e.message ?: e.javaClass.simpleName)
        }
    }
}
