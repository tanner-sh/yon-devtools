package com.tanner.bip.deps.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.tanner.abs.AbstractAnAction
import com.tanner.bip.deps.BipFrontendDepsService
import com.tanner.bip.deps.BipFrontendProjectScanner
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications
import java.nio.file.Paths

class InstallBipFrontendDepsAction : AbstractAnAction(), DumbAware {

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
            title = "正在扫描工作区前端工程…",
            backgroundWork = {
                BipFrontendProjectScanner.scanWorkspace(workspaceRoot)
            },
            onSuccess = { feProjects ->
                if (feProjects.isEmpty()) {
                    UapNotifications.warn(project, "未发现前端工程", "当前工作区下未扫描到包含 package.json 的前端工程")
                    return@run
                }
                if (feProjects.size == 1) {
                    launchInstallQueue(project, feProjects)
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
                            is InstallChoice.All -> launchInstallQueue(project, chosen.all)
                            is InstallChoice.Single -> launchInstallQueue(project, listOf(chosen.info))
                        }
                    }
                    .createPopup()
                    .showCenteredInCurrentWindow(project)
            }
        )
    }

    private fun launchInstallQueue(
        project: Project,
        queue: List<BipFrontendProjectScanner.FeProjectInfo>,
        index: Int = 0
    ) {
        if (index >= queue.size || project.isDisposed) {
            return
        }
        val current = queue[index]
        try {
            BipFrontendDepsService.installFrontendProjectInConsole(project, current) { exitCode ->
                if (exitCode == 0) {
                    if (index + 1 < queue.size) {
                        launchInstallQueue(project, queue, index + 1)
                    } else {
                        UapNotifications.info(
                            project,
                            "前端依赖安装完成",
                            "已完成 ${queue.size} 个前端工程的项目级 .npmrc 配置与 npm 依赖安装"
                        )
                    }
                } else {
                    UapNotifications.error(
                        project,
                        "前端依赖安装失败 (${current.name})",
                        "npm install 退出码：$exitCode，请查看底部 Run 控制台输出"
                    )
                }
            }
        } catch (e: Exception) {
            UapNotifications.error(project, "启动前端依赖安装失败", e.message ?: e.javaClass.simpleName)
        }
    }
}
