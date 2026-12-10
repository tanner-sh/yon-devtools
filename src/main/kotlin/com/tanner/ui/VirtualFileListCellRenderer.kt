package com.tanner.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import javax.swing.JList

class VirtualFileListCellRenderer(private val project: Project?) : ColoredListCellRenderer<VirtualFile>() {

    override fun customizeCellRenderer(
        list: JList<out VirtualFile>,
        value: VirtualFile?,
        index: Int,
        selected: Boolean,
        hasFocus: Boolean
    ) {
        if (value == null) {
            return
        }
        icon = if (value.isDirectory) AllIcons.Nodes.Folder else value.fileType.icon
        append(value.name, SimpleTextAttributes.REGULAR_ATTRIBUTES)

        val parentPath = value.parent?.path ?: return
        val basePath = project?.basePath
        val displayDir = if (!basePath.isNullOrBlank() && FileUtil.isAncestor(basePath, parentPath, false)) {
            FileUtil.getRelativePath(basePath, parentPath, '/') ?: parentPath
        } else {
            FileUtil.getLocationRelativeToUserHome(parentPath, false)
        }
        if (displayDir.isNotBlank()) {
            append("  $displayDir", SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
    }
}
