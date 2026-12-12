package com.tanner.navigation

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProvider
import com.intellij.icons.AllIcons
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.psi.PsiElement
import com.intellij.psi.xml.XmlDocument
import com.intellij.psi.xml.XmlTag
import com.intellij.psi.xml.XmlToken
import com.intellij.psi.xml.XmlTokenType
import com.intellij.xml.util.XmlTagUtil
import com.tanner.base.UapProjectEnvironment
import com.tanner.extend.action.ExtendCopyUtil
import com.tanner.ui.UapBackgroundTasks
import com.tanner.ui.UapNotifications
import com.tanner.ui.YonDevToolsBundle
import com.tanner.upm.action.EjbConfCopyUtil
import java.nio.file.Path

/**
 * Adds a one-click gutter action on the root tag of `META-INF/` `.upm`/`.rest` files
 * and `yyconfig/modules/` Action/Authorize `.xml` files (`<actions>` / `<authorizes>`) to sync
 * the edited configuration straight to `NC Home`.
 */
class UapConfigSyncLineMarkerProvider : LineMarkerProvider {

    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? {
        val token = element as? XmlToken ?: return null
        if (token.tokenType != XmlTokenType.XML_NAME) {
            return null
        }
        val tag = token.parent as? XmlTag ?: return null
        if (tag.parent !is XmlDocument) {
            return null
        }
        if (XmlTagUtil.getStartTagNameElement(tag) != token) {
            return null
        }

        val vFile = tag.containingFile?.virtualFile ?: return null
        if (!vFile.isWritable) {
            return null
        }
        val fileName = vFile.name
        val normalizedPath = vFile.path.replace('\\', '/')

        if ((fileName.endsWith(".upm") || fileName.endsWith(".rest")) &&
            vFile.parent?.name == "META-INF"
        ) {
            val tooltip = YonDevToolsBundle.message("gutter.sync.upm.tooltip")
            return LineMarkerInfo(
                token,
                token.textRange,
                AllIcons.Actions.BuildLoadChanges,
                { tooltip },
                { _, elt -> syncUpmOrRestFile(elt) },
                GutterIconRenderer.Alignment.LEFT,
                { tooltip }
            )
        }

        if (fileName.endsWith(".xml") &&
            normalizedPath.contains("/yyconfig/modules/") &&
            (tag.localName == "actions" || tag.localName == "authorizes")
        ) {
            val tooltip = YonDevToolsBundle.message("gutter.sync.extend.tooltip")
            return LineMarkerInfo(
                token,
                token.textRange,
                AllIcons.Nodes.SecurityRole,
                { tooltip },
                { _, elt -> syncExtendXmlFile(elt) },
                GutterIconRenderer.Alignment.LEFT,
                { tooltip }
            )
        }

        return null
    }

    private fun syncUpmOrRestFile(element: PsiElement) {
        val project = element.project
        val psiFile = element.containingFile ?: return
        val vFile = psiFile.virtualFile ?: return
        val homePath = UapProjectEnvironment.getInstance(project)?.uapHomePath.orEmpty()
        if (homePath.isBlank()) {
            UapNotifications.notifyMissingNcHome(project, "请先配置 NC Home 后再同步 UPM / REST 文件")
            return
        }
        FileDocumentManager.getInstance().getCachedDocument(vFile)?.let {
            FileDocumentManager.getInstance().saveDocument(it)
        }
        val util = EjbConfCopyUtil()
        val module = ModuleUtilCore.findModuleForFile(vFile, project)
        val ncModuleName = module?.let { util.getNCModuleName(it) }
        val sourcePath = vFile.path

        UapBackgroundTasks.run(
            project = project,
            title = "正在同步 ${vFile.name} 到 NC Home…",
            cancellable = true,
            backgroundWork = { indicator ->
                util.copy(homePath, ncModuleName, sourcePath, indicator)
            },
            onSuccess = { copied ->
                if (copied > 0) {
                    UapNotifications.info(project, "UPM 配置已同步", "已将 ${vFile.name} 同步到 NC Home")
                } else {
                    UapNotifications.warn(project, "未同步文件", "请确认 ${vFile.name} 位于有效的 UAP 模块 META-INF 下")
                }
            },
            errorNotificationTitle = "同步 UPM 配置失败"
        )
    }

    private fun syncExtendXmlFile(element: PsiElement) {
        val project = element.project
        val psiFile = element.containingFile ?: return
        val vFile = psiFile.virtualFile ?: return
        val env = UapProjectEnvironment.getInstance(project)
        val homePath = env?.uapHomePath.orEmpty()
        if (homePath.isBlank()) {
            UapNotifications.notifyMissingNcHome(project, "请先配置 NC Home 后再同步鉴权文件")
            return
        }
        FileDocumentManager.getInstance().getCachedDocument(vFile)?.let {
            FileDocumentManager.getInstance().saveDocument(it)
        }
        val source = Path.of(vFile.path)
        val activeWebApp = env?.activeWebApp

        UapBackgroundTasks.run(
            project = project,
            title = "正在同步 ${vFile.name} 到 NC Home…",
            cancellable = true,
            backgroundWork = { indicator ->
                ExtendCopyUtil.copyToNCHome(homePath, source, activeWebApp, indicator)
            },
            onSuccess = { copied ->
                if (copied > 0) {
                    UapNotifications.info(project, "鉴权配置已同步", "已将 ${vFile.name} 同步到 NC Home")
                } else {
                    UapNotifications.warn(project, "未同步鉴权文件", "未匹配到有效的 yyconfig 路径")
                }
            },
            errorNotificationTitle = "同步鉴权文件失败"
        )
    }
}
