package com.tanner.actionsearch

import com.intellij.icons.AllIcons
import com.intellij.ide.actions.searcheverywhere.SearchEverywhereContributor
import com.intellij.ide.actions.searcheverywhere.SearchEverywhereContributorFactory
import com.intellij.ide.actions.searcheverywhere.SearchEverywhereManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.util.Processor
import com.tanner.base.UapProjectEnvironment
import com.tanner.ui.UapNotifications
import java.util.Locale
import javax.swing.JList
import javax.swing.ListCellRenderer

class UapActionSearchEverywhereContributor(
    private val initEvent: AnActionEvent
) : SearchEverywhereContributor<NccActionItem>, DumbAware {

    companion object {
        const val CONTRIBUTOR_ID: String = "UapActionSearchEverywhereContributor"
    }

    private val project: Project? = initEvent.project

    @Volatile
    private var cachedHome: String? = null

    @Volatile
    private var cachedItems: List<NccActionItem>? = null

    override fun getSearchProviderId(): String = CONTRIBUTOR_ID

    override fun getGroupName(): String = "UAP Actions"

    override fun getSortWeight(): Int = 350

    override fun showInFindResults(): Boolean = false

    override fun fetchElements(
        pattern: String,
        progressIndicator: ProgressIndicator,
        consumer: Processor<in NccActionItem>
    ) {
        val activeProject = project ?: return
        if (pattern.isBlank()) {
            return
        }
        val currentHome = UapProjectEnvironment.getInstance(activeProject)?.uapHomePath.orEmpty()
        if (currentHome.isBlank()) {
            return
        }
        var items = cachedItems
        if (items == null || cachedHome != currentHome) {
            items = MyChooseByNameItemProvider.loadAllNccActionItems(activeProject, progressIndicator)
            cachedHome = currentHome
            cachedItems = items
        }
        val normalized = pattern.trim().lowercase(Locale.ROOT)
        for (item in items) {
            progressIndicator.checkCanceled()
            if (MyChooseByNameItemProvider.matches(item, normalized)) {
                if (!consumer.process(item)) {
                    return
                }
            }
        }
    }

    override fun processSelectedItem(
        selected: NccActionItem,
        modifiers: Int,
        searchText: String
    ): Boolean {
        val activeProject = project ?: return false
        val className = selected.clazz?.trim().orEmpty()
        if (className.isEmpty()) {
            return false
        }
        if (!DumbService.isDumb(activeProject)) {
            val psiClass = ApplicationManager.getApplication().runReadAction(
                Computable {
                    JavaPsiFacade.getInstance(activeProject)
                        .findClass(className, GlobalSearchScope.allScope(activeProject))
                }
            )
            if (psiClass != null) {
                psiClass.navigate(true)
                return true
            }
        }
        ApplicationManager.getApplication().invokeLater {
            if (!activeProject.isDisposed) {
                val seManager = SearchEverywhereManager.getInstance(activeProject)
                if (seManager != null) {
                    seManager.show("ClassSearchEverywhereContributor", className, initEvent)
                } else {
                    UapNotifications.warn(activeProject, "未定位到 Action 类", className)
                }
            }
        }
        return true
    }

    override fun getElementsRenderer(): ListCellRenderer<in NccActionItem> {
        return object : ColoredListCellRenderer<NccActionItem>() {
            override fun customizeCellRenderer(
                list: JList<out NccActionItem>,
                value: NccActionItem?,
                index: Int,
                selected: Boolean,
                hasFocus: Boolean
            ) {
                if (value == null) return
                icon = AllIcons.Nodes.Class
                val title = value.label?.takeIf { it.isNotBlank() } ?: value.name.orEmpty()
                append(title, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                if (!value.name.isNullOrBlank() && value.name != title) {
                    append("  [${value.name}]", SimpleTextAttributes.GRAYED_BOLD_ATTRIBUTES)
                }
                if (!value.clazz.isNullOrBlank()) {
                    append("  —  ${value.clazz}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
            }
        }
    }

    override fun getDataForItem(element: NccActionItem, dataId: String): Any? = null

    class Factory : SearchEverywhereContributorFactory<NccActionItem> {
        override fun createContributor(initEvent: AnActionEvent): SearchEverywhereContributor<NccActionItem> {
            return UapActionSearchEverywhereContributor(initEvent)
        }
    }
}
