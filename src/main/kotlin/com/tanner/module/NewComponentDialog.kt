package com.tanner.module

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.COLUMNS_LARGE
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.tanner.base.BusinessException
import com.tanner.base.ConfigureFileUtil
import com.tanner.base.ProjectManager
import com.tanner.base.XmlUtil
import com.tanner.ui.UapNotifications
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.File
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.text.MessageFormat
import java.util.UUID
import javax.xml.XMLConstants
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.event.DocumentEvent

class NewComponentDialog(private val event: AnActionEvent) : DialogWrapper(event.project) {

    private val letterOnlyRegex = Regex("[a-zA-Z]+")
    private val nameField = JBTextField()
    private val displayField = JBTextField()
    private var displayManuallyEdited = false
    private var syncingDisplay = false
    private val moduleRootPath: String = event.getData(CommonDataKeys.VIRTUAL_FILE)?.path.orEmpty()
    private val centerPanel: DialogPanel

    init {
        nameField.emptyText.text = "例如：billmanage（仅英文字母）"
        displayField.emptyText.text = "例如：billmanage（仅英文字母）"

        centerPanel = panel {
            row("所属模块：") {
                label(File(moduleRootPath).name.ifEmpty { "-" })
            }
            row("组件编码：") {
                cell(nameField)
                    .columns(COLUMNS_LARGE)
                    .align(AlignX.FILL)
                    .focused()
                    .comment("仅限英文字母，将创建组件目录及 src/public、src/private、src/client 源码根")
                    .validationOnInput { validateComponentField(it.text, "组件编码", checkDuplicate = true) }
                    .validationOnApply { validateComponentField(it.text, "组件编码", checkDuplicate = true) }
            }
            row("显示名称：") {
                cell(displayField)
                    .columns(COLUMNS_LARGE)
                    .align(AlignX.FILL)
                    .comment("写入 component.xml 与 manifest.xml 的 displayName 属性")
                    .validationOnInput { validateComponentField(it.text, "显示名称", checkDuplicate = false) }
                    .validationOnApply { validateComponentField(it.text, "显示名称", checkDuplicate = false) }
            }
        }

        nameField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                if (!displayManuallyEdited) {
                    syncingDisplay = true
                    try {
                        displayField.text = nameField.text.trim()
                    } finally {
                        syncingDisplay = false
                    }
                }
            }
        })
        displayField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                if (!syncingDisplay) {
                    displayManuallyEdited = displayField.text.trim() != nameField.text.trim()
                }
            }
        })

        title = "新建 UAP 组件"
        isResizable = true
        init()
        okAction.putValue(Action.NAME, "创建")
        cancelAction.putValue(Action.NAME, "取消")
    }

    private fun validateComponentField(raw: String, label: String, checkDuplicate: Boolean): ValidationInfo? {
        val value = raw.trim()
        if (value.isEmpty()) {
            return ValidationInfo("请输入$label")
        }
        if (!letterOnlyRegex.matches(value)) {
            return ValidationInfo("${label}仅支持英文字母")
        }
        if (checkDuplicate && moduleRootPath.isNotEmpty() && File(moduleRootPath, value).exists()) {
            return ValidationInfo("组件目录 \"$value\" 已存在，请更换编码")
        }
        return null
    }

    override fun doOKAction() {
        if (centerPanel.validateAll().isNotEmpty()) {
            return
        }
        val project = event.project ?: return
        val name = nameField.text.trim()
        val display = displayField.text.trim()
        val moduleRoot = File(moduleRootPath)

        try {
            createComponentWithRollback(
                moduleRoot = moduleRoot,
                name = name,
                display = display,
                util = ConfigureFileUtil(),
                afterFilesWritten = { componentDir, manifest, dirs ->
                    val moduleName = componentDir.parentFile.name
                    val module = ProjectManager.getInstance().getModule(project, moduleName)
                        ?: throw BusinessException("未找到所属模块: $moduleName")
                    val modifiableModel = ModuleRootManager.getInstance(module).modifiableModel
                    val contentEntries = modifiableModel.contentEntries
                    if (contentEntries.isEmpty()) {
                        modifiableModel.dispose()
                        throw BusinessException("模块缺少内容根目录: ${module.name}")
                    }
                    val contentEntry = contentEntries[0]
                    for (dir in dirs) {
                        if (dir.contains("src")) {
                            val path = FileUtil.toSystemIndependentName(File(componentDir, dir).path)
                            val sourceRoot = LocalFileSystem.getInstance().refreshAndFindFileByPath(path)
                            if (sourceRoot == null) {
                                modifiableModel.dispose()
                                throw BusinessException("无法刷新源码目录: $dir")
                            }
                            contentEntry.addSourceFolder(sourceRoot, false)
                        }
                    }
                    ApplicationManager.getApplication().runWriteAction { modifiableModel.commit() }
                    LocalFileSystem.getInstance().refreshAndFindFileByIoFile(manifest)
                    UapNotifications.info(project, "UAP 组件已创建", "已在模块 $moduleName 下创建组件 $name")
                }
            )
            super.doOKAction()
        } catch (e: Exception) {
            UapNotifications.error(project, "创建 UAP 组件失败", e.message ?: e.javaClass.simpleName)
        }
    }

    override fun getPreferredFocusedComponent(): JComponent = nameField

    override fun getDimensionServiceKey(): String = "yon.devtools.new.component.dialog"

    override fun createCenterPanel(): JComponent = centerPanel

    companion object {
        private val COMPONENT_SUBDIRS = arrayOf(
            "META-INF", "METADATA", "resources",
            "src/public", "src/private", "src/client",
            "script/conf", "config"
        )

        /**
         * Creates a UAP component directory tree and updates/creates `manifest.xml` with strict rollback:
         * - Fails fast if an existing `manifest.xml` cannot be read (never deletes or modifies it).
         * - Only deletes `componentDir` if this call created it.
         * - Restores original `manifest.xml` byte-for-byte on rollback if it existed prior to this call,
         *   or deletes `manifest.xml` only if this call created it.
         * - Surfaces rollback failures in the thrown exception instead of swallowing them silently.
         */
        @JvmStatic
        @Throws(BusinessException::class)
        fun createComponentWithRollback(
            moduleRoot: File,
            name: String,
            display: String,
            util: ConfigureFileUtil = ConfigureFileUtil(),
            afterFilesWritten: (componentDir: File, manifest: File, dirs: Array<String>) -> Unit = { _, _, _ -> }
        ) {
            val componentDir = File(moduleRoot, name)
            if (componentDir.exists()) {
                throw BusinessException("组件目录已存在，拒绝覆盖: ${componentDir.path}")
            }
            val manifest = File(moduleRoot, "manifest.xml")
            val manifestPath = manifest.toPath()
            val manifestExisted = Files.exists(manifestPath)
            val originalManifestBytes: ByteArray? = if (manifestExisted) {
                try {
                    Files.readAllBytes(manifestPath)
                } catch (e: Exception) {
                    throw BusinessException("读取原有 manifest.xml 失败，已中止创建以保护原文件: ${e.message}", e)
                }
            } else {
                null
            }

            val componentTemplate = util.readTemplate("component.xml")
            val componentContent = MessageFormat.format(componentTemplate, name, display)
            val newManifest = if (originalManifestBytes != null) {
                appendComponentToManifestXml(originalManifestBytes, name, display)
            } else {
                val manifestTemplate = util.readTemplate("manifest.xml")
                MessageFormat.format(manifestTemplate, name, display)
            }
            verifyManifestRegistersComponentExactlyOnce(newManifest.toByteArray(StandardCharsets.UTF_8), name)

            var componentDirCreated = false
            var manifestWritten = false
            try {
                if (!componentDir.mkdirs() && !componentDir.isDirectory) {
                    throw BusinessException("无法创建组件目录: ${componentDir.path}")
                }
                componentDirCreated = true
                for (dir in COMPONENT_SUBDIRS) {
                    val dirFile = File(componentDir, dir)
                    if (!dirFile.mkdirs() && !dirFile.isDirectory) {
                        throw BusinessException("无法创建组件目录: ${dirFile.path}")
                    }
                }
                util.outFile(File(componentDir, "component.xml"), componentContent, "utf-8", false)
                writeBytesAtomically(manifestPath, newManifest.toByteArray(StandardCharsets.UTF_8))
                manifestWritten = true
                afterFilesWritten(componentDir, manifest, COMPONENT_SUBDIRS)
            } catch (e: Exception) {
                val rollbackErrors = ArrayList<String>()
                if (componentDirCreated) {
                    if (!FileUtil.delete(componentDir) && componentDir.exists()) {
                        rollbackErrors.add("清理新建组件目录失败: ${componentDir.path}")
                    }
                }
                if (manifestWritten) {
                    try {
                        if (manifestExisted && originalManifestBytes != null) {
                            writeBytesAtomically(manifestPath, originalManifestBytes)
                        } else if (!manifestExisted) {
                            Files.deleteIfExists(manifestPath)
                        }
                    } catch (rbErr: Exception) {
                        rollbackErrors.add("恢复 manifest.xml 失败: ${rbErr.message}")
                    }
                }
                if (rollbackErrors.isNotEmpty()) {
                    val msg = "${e.message ?: e.javaClass.simpleName}（回滚异常: ${rollbackErrors.joinToString("; ")}）"
                    throw BusinessException(msg, e)
                }
                if (e is BusinessException) {
                    throw e
                }
                throw BusinessException(e.message ?: e.javaClass.simpleName, e)
            }
        }

        private fun appendComponentToManifestXml(
            originalBytes: ByteArray,
            name: String,
            display: String
        ): String {
            val doc = try {
                XmlUtil.parseWithRestrictedDoctype(ByteArrayInputStream(originalBytes))
            } catch (e: Exception) {
                throw BusinessException("解析现有 manifest.xml 失败: ${e.message}", e)
            }
            val root = doc.documentElement
                ?: throw BusinessException("现有 manifest.xml 缺少根节点")
            val rootName = root.localName ?: root.tagName
            if (rootName != "Manifest") {
                throw BusinessException("现有 manifest.xml 根节点不是 <Manifest>: <$rootName>")
            }
            if (countRegisteredComponents(root, name) > 0) {
                throw BusinessException("manifest.xml 中已存在同名组件: $name")
            }

            val ns = root.namespaceURI
            fun createEl(tag: String): Element =
                if (ns.isNullOrBlank()) doc.createElement(tag) else doc.createElementNS(ns, tag)

            val compElem = createEl("BusinessComponet")
            compElem.setAttribute("dispname", display)
            compElem.setAttribute("name", name)
            for (sub in listOf("client", "private", "public", "resource", "test")) {
                compElem.appendChild(doc.createTextNode("\n        "))
                compElem.appendChild(createEl(sub))
            }
            compElem.appendChild(doc.createTextNode("\n    "))

            root.appendChild(doc.createTextNode("\n    "))
            root.appendChild(compElem)
            root.appendChild(doc.createTextNode("\n"))

            val originalHead = String(originalBytes, 0, minOf(originalBytes.size, 64), StandardCharsets.UTF_8).trimStart()
            val includeDecl = originalHead.startsWith("<?xml")
            val tf = TransformerFactory.newInstance()
            runCatching { tf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            val transformer = tf.newTransformer()
            transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, if (includeDecl) "no" else "yes")
            transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8")
            val writer = StringWriter()
            transformer.transform(DOMSource(doc), StreamResult(writer))
            return writer.toString()
        }

        private fun countRegisteredComponents(root: Element, targetName: String): Int {
            var count = 0
            var child: Node? = root.firstChild
            while (child != null) {
                if (child.nodeType == Node.ELEMENT_NODE) {
                    val el = child as Element
                    val tag = el.localName ?: el.tagName
                    if ((tag == "BusinessComponet" || tag == "BusinessComponent") &&
                        el.getAttribute("name") == targetName
                    ) {
                        count++
                    }
                }
                child = child.nextSibling
            }
            return count
        }

        @Throws(BusinessException::class)
        private fun verifyManifestRegistersComponentExactlyOnce(manifestBytes: ByteArray, targetName: String) {
            val doc = try {
                XmlUtil.parseWithRestrictedDoctype(ByteArrayInputStream(manifestBytes))
            } catch (e: Exception) {
                throw BusinessException("校验更新后的 manifest.xml 失败: ${e.message}", e)
            }
            val root = doc.documentElement
                ?: throw BusinessException("校验更新后的 manifest.xml 失败：缺少根节点")
            val occurrences = countRegisteredComponents(root, targetName)
            if (occurrences != 1) {
                throw BusinessException("校验更新后的 manifest.xml 失败：目标组件 $targetName 登记次数为 $occurrences（预期 1 次）")
            }
        }

        private fun writeBytesAtomically(target: Path, bytes: ByteArray) {
            val normTarget = target.toAbsolutePath().normalize()
            val parent = normTarget.parent ?: throw BusinessException("无效文件路径: $target")
            Files.createDirectories(parent)
            val tmp = parent.resolve(".${normTarget.fileName}.${UUID.randomUUID().toString().take(8)}.tmp")
            try {
                Files.write(tmp, bytes)
                Files.move(tmp, normTarget, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(tmp)
            }
        }
    }
}
