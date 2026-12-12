package com.tanner.extend.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.util.text.StringUtil
import com.tanner.abs.AbstractAnAction
import com.tanner.base.ModuleRootUtil
import com.tanner.base.UapProjectEnvironment
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications
import java.nio.file.Path

class CopyExtendAction : AbstractAnAction() {

    override fun doAction(event: AnActionEvent) {
        val project = event.project
        val selected = getSelectFile(event)
        val environment = UapProjectEnvironment.getInstance(project) ?: return
        val homePath = environment.uapHomePath
        if (StringUtil.isEmptyOrSpaces(homePath)) {
            UapNotifications.notifyMissingNcHome(project, "请先配置 NC Home 后再复制鉴权文件")
            return
        }
        val source = if (selected == null) null else Path.of(selected.path)
        UapBackgroundTasks.run(
            project = project,
            title = "正在复制鉴权文件到 NC Home…",
            cancellable = true,
            isDisposedCheck = null,
            onUiPrepare = null,
            onUiRestore = null,
            backgroundWork = { indicator ->
                try {
                    ExtendCopyUtil.copyToNCHome(homePath, source, environment.activeWebApp, indicator)
                } catch (e: RuntimeException) {
                    throw e
                } catch (e: Exception) {
                    throw IllegalStateException(e.message, e)
                }
            },
            onSuccess = { copied ->
                if (copied == 0) {
                    UapNotifications.warn(project, "未找到鉴权文件", "当前目录下未找到可复制的鉴权 XML 文件")
                } else {
                    UapNotifications.info(
                        project, "鉴权文件已同步",
                        "已成功复制 $copied 个鉴权配置文件到 NC Home"
                    )
                }
            },
            onFailure = null,
            onCanceled = null,
            errorNotificationTitle = "复制鉴权文件失败"
        )
    }

    override fun update(e: AnActionEvent) {
        val selectFile = getSelectFile(e)
        var flag: Boolean
        if (selectFile == null || selectFile.parent == null) {
            flag = false
        } else if (!selectFile.isDirectory) {
            val parentName = selectFile.parent.name
            flag = selectFile.name.endsWith(".xml") &&
                    selectFile.path.contains("yyconfig/modules") &&
                    ("action" == parentName || "authorize" == parentName)
        } else {
            flag = isModuleChild(selectFile, e)
            if (flag) {
                val module = getSelectModule(e)
                val moduleRoot = if (module == null) null else ModuleRootUtil.findPrimaryContentRoot(module)
                if (moduleRoot != null && selectFile.parent == moduleRoot) {
                    flag = selectFile.findChild("component.xml") != null
                }
            }
        }
        e.presentation.isEnabledAndVisible = flag
    }
}
