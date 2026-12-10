package com.tanner.ui

import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.components.JBTextField
import java.io.File

object UapUiComponents {

    @JvmStatic
    @JvmOverloads
    fun createDirectoryBrowseField(
        project: Project?,
        chooserTitle: String,
        emptyText: String? = null,
        fallbackPathSupplier: (() -> String?)? = null
    ): TextFieldWithBrowseButton {
        val field = TextFieldWithBrowseButton()
        if (!emptyText.isNullOrBlank()) {
            (field.textField as? JBTextField)?.emptyText?.text = emptyText
        }
        field.addActionListener {
            val currentPath = field.text.trim().ifBlank {
                fallbackPathSupplier?.invoke().orEmpty().ifBlank {
                    project?.basePath.orEmpty()
                }
            }
            val descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor()
                .withTitle(chooserTitle)
            val initialVf = if (currentPath.isNotBlank()) {
                LocalFileSystem.getInstance().findFileByIoFile(File(currentPath))
            } else {
                null
            }
            val selected = FileChooser.chooseFile(descriptor, project, initialVf)
            if (selected != null) {
                field.text = FileUtil.toSystemDependentName(selected.path)
            }
        }
        return field
    }

    @JvmStatic
    @JvmOverloads
    fun createFileBrowseField(
        project: Project?,
        chooserTitle: String,
        emptyText: String? = null,
        allowedExtensions: Set<String> = emptySet(),
        fallbackPathSupplier: (() -> String?)? = null
    ): TextFieldWithBrowseButton {
        val field = TextFieldWithBrowseButton()
        if (!emptyText.isNullOrBlank()) {
            (field.textField as? JBTextField)?.emptyText?.text = emptyText
        }
        field.addActionListener {
            val currentPath = field.text.trim().ifBlank {
                fallbackPathSupplier?.invoke().orEmpty().ifBlank {
                    project?.basePath.orEmpty()
                }
            }
            val normalizedExts = allowedExtensions.map { it.lowercase() }.toSet()
            val descriptor = FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor()
                .withTitle(chooserTitle)
                .withFileFilter { vf ->
                    normalizedExts.isEmpty() || vf.extension?.lowercase() in normalizedExts
                }
            val initialVf = if (currentPath.isNotBlank()) {
                LocalFileSystem.getInstance().findFileByIoFile(File(currentPath))
            } else {
                null
            }
            val selected = FileChooser.chooseFile(descriptor, project, initialVf)
            if (selected != null) {
                field.text = FileUtil.toSystemDependentName(selected.path)
            }
        }
        return field
    }
}
