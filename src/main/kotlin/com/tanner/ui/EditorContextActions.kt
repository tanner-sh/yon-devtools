package com.tanner.ui

import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Computable
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiShortNamesCache
import com.tanner.actionsearch.MyChooseByNameItemProvider
import com.tanner.base.UapProjectEnvironment
import com.tanner.datadictionary.action.DataDictionaryExportDlg
import com.tanner.logwatcher.UapToolWindowContentBuilder
import com.tanner.patcher.action.ExportPatcherUtil
import java.nio.file.Path

object EditorSelection {
    private val frame = Regex("""(?:^|\s)(?:at\s+)?(?:[^\s(]+/)?([\w.$]+)\.[\w$<>]+\([^():\n]+:(\d+)\)""")
    private val table = Regex("[A-Za-z_][A-Za-z_0-9$#]*")
    private val clazz = Regex("""[\w$]+(?:\.[\w$]+)*""")

    fun isTable(text: String) = table.matches(text)
    fun isClass(text: String) = clazz.matches(text)
    fun frames(text: String) = frame.findAll(text).mapNotNull {
        val line = it.groupValues[2].toIntOrNull()?.takeIf { n -> n > 0 } ?: return@mapNotNull null
        it.groupValues[1].substringBefore('$') to line
    }
}

abstract class SelectedTextAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    private fun selection(e: AnActionEvent): String? {
        val model = e.getData(CommonDataKeys.EDITOR)?.selectionModel ?: return null
        if (model.selectionEnd - model.selectionStart !in 1..32768) return null
        return model.selectedText?.trim()?.trim('"', '\'', '`')?.takeIf { it.isNotBlank() && accepts(it) }
    }

    protected open fun accepts(text: String) = text.length <= 512 && '\n' !in text
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null && selection(e) != null
    }
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        execute(project, selection(e) ?: return)
    }
    protected abstract fun execute(project: Project, text: String)
}

class SelectedDictionaryAction : SelectedTextAction() {
    override fun accepts(text: String) = EditorSelection.isTable(text)
    override fun execute(project: Project, text: String) = DataDictionaryExportDlg(project).apply {
        prefill(listOf(text))
    }.show()
}

class SelectedLanguageAction : SelectedTextAction() {
    override fun execute(project: Project, text: String) = UapToolWindowContentBuilder.activateLangSearchTab(project, text)
}

class SelectedStackAction : SelectedTextAction() {
    override fun accepts(text: String) = EditorSelection.frames(text).any()
    override fun execute(project: Project, text: String) = lookup(project, text, Lookup.STACK)
}

class SelectedNccAction : SelectedTextAction() {
    override fun execute(project: Project, text: String) = lookup(project, text, Lookup.ACTION)
}

class SelectedDeploymentAction : SelectedTextAction() {
    override fun accepts(text: String) = EditorSelection.isClass(text)
    override fun execute(project: Project, text: String) = lookup(project, text, Lookup.DEPLOYMENT)
}

private enum class Lookup { ACTION, STACK, DEPLOYMENT }
private data class Location(val file: VirtualFile, val line: Int, val module: String?, val deployment: String? = null)

private fun lookup(project: Project, text: String, kind: Lookup) {
    val env = UapProjectEnvironment.getInstance(project)
    val home = env?.uapHomePath.orEmpty()
    if (kind == Lookup.ACTION && home.isBlank()) {
        UapNotifications.notifyMissingNcHome(project)
        return
    }
    UapBackgroundTasks.run(
        project, "定位选中的代码…",
        backgroundWork = { indicator ->
            val names = when (kind) {
                Lookup.STACK -> EditorSelection.frames(text)
                Lookup.ACTION -> MyChooseByNameItemProvider.loadAllNccActionItems(project, indicator)
                    .asSequence().filter { it.name.equals(text, true) || it.label == text }
                    .mapNotNull { it.clazz }.map { it to 1 }
                Lookup.DEPLOYMENT -> sequenceOf(text to 1)
            }
            val candidates = names.distinct().map { (name, line) ->
                indicator.checkCanceled()
                ApplicationManager.getApplication().runReadAction(Computable {
                    val scope = GlobalSearchScope.allScope(project)
                    val classes = if ('.' in name) listOfNotNull(JavaPsiFacade.getInstance(project)
                        .findClass(name.substringBefore('$'), scope))
                    else PsiShortNamesCache.getInstance(project).getClassesByName(name, scope).toList()
                    classes.mapNotNull {
                        val file = it.navigationElement.containingFile?.virtualFile ?: return@mapNotNull null
                        Location(file, line, ModuleUtilCore.findModuleForPsiElement(it)?.name)
                    }
                })
            }.firstOrNull { it.isNotEmpty() }.orEmpty()
            if (kind != Lookup.DEPLOYMENT) candidates else candidates.map { location ->
                val version = env?.uapVersion.orEmpty()
                val server = env?.activeWebApp.orEmpty().ifBlank { if (version == "fbip81") "fbip" else "nccloud" }
                val util = ExportPatcherUtil(project, arrayOf(location.file), ".", "preview", false, server,
                    false, "", false, false, false, "", "", "dev", version.ifBlank { "ncc" })
                val mapping = util.preview(indicator).firstOrNull()
                val relative = mapping?.target.orEmpty().replace('\\', '/').removePrefix("replacement/")
                val target = when {
                    relative.isBlank() -> "未找到部署映射"
                    home.isBlank() -> relative
                    else -> Path.of(home).resolve(relative)
                }
                location.copy(deployment = listOfNotNull(target, mapping?.problem).joinToString("\n"))
            }
        },
        onSuccess = { locations ->
            if (locations.isEmpty()) {
                UapNotifications.warn(project, "未找到匹配的源码", "请检查选区、项目索引和依赖源码")
                return@run
            }
            fun select(location: Location) {
                if (project.isDisposed) return
                if (kind == Lookup.DEPLOYMENT) {
                    Messages.showInfoMessage(project, "模块：${location.module ?: "外部依赖"}\n源码：${location.file.path}\n部署：${location.deployment}", text)
                } else if (location.file.isValid) {
                    OpenFileDescriptor(project, location.file, location.line - 1, 0).navigate(true)
                }
            }
            if (locations.size == 1) select(locations.first())
            else com.intellij.openapi.ui.popup.JBPopupFactory.getInstance()
                .createPopupChooserBuilder(locations.map { it.file.path })
                .setTitle("请选择源码")
                .setItemChosenCallback { path -> select(locations.first { it.file.path == path }) }
                .createPopup().showCenteredInCurrentWindow(project)
        }
    )
}
