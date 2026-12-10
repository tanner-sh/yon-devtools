package com.tanner.upm.action

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.util.text.StringUtil
import com.tanner.abs.AbstractAnAction
import com.tanner.base.ModuleRootUtil
import com.tanner.base.UapProjectEnvironment
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications

/**
 * 复制upm、res文件到nchome
 */
class CopyUpmAction : AbstractAnAction() {

    override fun doAction(event: AnActionEvent) {
        val util = EjbConfCopyUtil()
        val project = event.project
        val module = getSelectModule(event)
        val selected = getSelectFile(event)
        val environment = UapProjectEnvironment.getInstance(project) ?: return
        val homePath = environment.uapHomePath
        if (StringUtil.isEmptyOrSpaces(homePath)) {
            UapNotifications.notifyMissingNcHome(project, "请先配置 NC Home 后再复制 UPM/REST 文件")
            return
        }
        val ncModuleName = if (module == null) null else util.getNCModuleName(module)
        val sourcePath = selected?.path
        UapBackgroundTasks.run(
            project = project,
            title = "正在复制 UPM / REST 配置到 NC Home…",
            cancellable = true,
            isDisposedCheck = null,
            onUiPrepare = null,
            onUiRestore = null,
            backgroundWork = { indicator ->
                try {
                    util.copy(homePath, ncModuleName, sourcePath, indicator)
                } catch (e: RuntimeException) {
                    throw e
                } catch (e: Exception) {
                    throw IllegalStateException(e.message, e)
                }
            },
            onSuccess = { copied ->
                if (copied == 0) {
                    UapNotifications.warn(project, "未找到配置文件", "当前目录下未找到可复制的 UPM / REST 文件")
                } else {
                    UapNotifications.info(
                        project, "UPM 配置已同步",
                        "已成功复制 $copied 个 UPM / REST 文件到 NC Home"
                    )
                }
            },
            onFailure = null,
            onCanceled = null,
            errorNotificationTitle = "复制 UPM 文件失败"
        )
    }

    override fun update(e: AnActionEvent) {
        val selectFile = getSelectFile(e)
        var flag: Boolean
        if (selectFile == null || selectFile.parent == null) {
            flag = false
        } else if (!selectFile.isDirectory) {
            val name = selectFile.name
            flag = selectFile.path.contains("META-INF") &&
                    (name.endsWith(".upm") || name.endsWith(".rest"))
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
