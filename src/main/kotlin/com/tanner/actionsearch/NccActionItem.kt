package com.tanner.actionsearch

import com.intellij.icons.AllIcons
import com.intellij.navigation.ItemPresentation
import com.intellij.navigation.NavigationItem
import com.intellij.openapi.util.NlsSafe
import javax.swing.Icon

class NccActionItem(
    private val name: String?,
    val label: String?,
    val clazz: String?
) : NavigationItem {

    override fun getName(): String? {
        return name
    }

    private val searchName = name.orEmpty().lowercase()
    private val searchLabel = label.orEmpty().lowercase()
    private val searchClass = clazz.orEmpty().lowercase()

    internal fun matches(pattern: String): Boolean =
        searchName.contains(pattern) || searchLabel.contains(pattern) || searchClass.contains(pattern)

    override fun getPresentation(): ItemPresentation? {
        return object : ItemPresentation {
            override fun getPresentableText(): @NlsSafe String? {
                return (if (label.isNullOrBlank()) name else label) + " [" + name + "]"
            }

            override fun getLocationString(): @NlsSafe String? {
                return clazz
            }

            override fun getIcon(unused: Boolean): Icon? {
                return AllIcons.Nodes.Class
            }
        }
    }

    override fun navigate(requestFocus: Boolean) {
    }

    override fun canNavigate(): Boolean {
        return false
    }

    override fun canNavigateToSource(): Boolean {
        return false
    }

    override fun toString(): String {
        return "NccActionItem{" +
                "name='" + name + '\'' +
                ", label='" + label + '\'' +
                ", clazz='" + clazz + '\'' +
                '}'
    }
}
