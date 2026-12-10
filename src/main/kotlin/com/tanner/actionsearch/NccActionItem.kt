package com.tanner.actionsearch

import com.intellij.icons.AllIcons
import com.intellij.navigation.ItemPresentation
import com.intellij.navigation.NavigationItem
import com.intellij.openapi.util.NlsSafe
import javax.swing.Icon

class NccActionItem(
    private var name: String?,
    var label: String?,
    var clazz: String?
) : NavigationItem {

    override fun getName(): String? {
        return name
    }

    fun setName(name: String?) {
        this.name = name
    }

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
