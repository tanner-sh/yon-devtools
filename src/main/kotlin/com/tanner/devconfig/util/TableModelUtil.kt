package com.tanner.devconfig.util

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.tanner.base.BusinessException
import com.tanner.base.ModuleFileUtil
import com.tanner.base.UapProjectEnvironment
import com.tanner.base.XmlUtil
import com.tanner.debug.util.CreatApplicationConfigurationUtil
import com.tanner.ui.BulkTableModel
import org.w3c.dom.Document
import java.io.File
import java.io.FileInputStream
import javax.swing.JTable
import javax.swing.table.TableModel

object TableModelUtil {

    /**
     * 必选模块面板
     */
    const val MODULE_TYPE_MUST: Int = 0

    /**
     * 启动模块面板
     */
    const val MODULE_TYPE_SEL: Int = 1

    @JvmStatic
    fun createMustModel(): BulkTableModel {
        return object : BulkTableModel(
            arrayOf("序号", "选中", "模块名称"),
            arrayOf<Class<*>>(Int::class.javaObjectType, Boolean::class.javaObjectType, String::class.java),
            setOf(1)
        ) {
            override fun isCellEditable(row: Int, column: Int): Boolean {
                val moduleName = getValueAt(row, 2)
                return column == 1
                        && (moduleName !is String || !ModuleFileUtil.getMustMoudleSet().contains(moduleName))
            }
        }
    }

    @JvmStatic
    fun createSelModel(): BulkTableModel {
        return BulkTableModel(
            arrayOf("序号", "启动", "模块名称"),
            arrayOf<Class<*>>(Int::class.javaObjectType, Boolean::class.javaObjectType, String::class.java),
            setOf(1)
        )
    }

    @JvmStatic
    fun loadModuleData(homePath: String?, mustModuleStr: String?, selModuleStr: String?): ModuleTableData {
        val moduleFile = File(homePath + File.separator + "modules")
        val moduleList = ArrayList<String>()
        if (moduleFile.exists()) {
            val moduleArr = moduleFile.listFiles()
            if (moduleArr != null) {
                for (module in moduleArr) {
                    val moduleName = getNCModuleName(module)
                    if (moduleName != null && !StringUtil.isEmptyOrSpaces(moduleName)) {//判定是nc模块
                        moduleList.add(module.name)
                    }
                }
            }
        }
        //排序
        moduleList.sort()
        //获取模块配置
        val mustModuleSet: Set<String> = if (mustModuleStr == null || StringUtil.isEmptyOrSpaces(mustModuleStr)) {
            ModuleFileUtil.getMustMoudleSet()
        } else {
            HashSet(splitByComma(mustModuleStr))
        }
        val exModuleSet = HashSet<String>()
        if (selModuleStr != null && !StringUtil.isEmptyOrSpaces(selModuleStr)) {
            exModuleSet.addAll(splitByComma(selModuleStr))
        }
        val mustRows = ArrayList<Array<Any?>>(moduleList.size)
        val selectedRows = ArrayList<Array<Any?>>(moduleList.size)
        var i = 1
        for (str in moduleList) {
            var checked = mustModuleSet.contains(str)
            mustRows.add(arrayOf(i, checked, str))
            checked = exModuleSet.contains(str)
            selectedRows.add(arrayOf(i, !checked, str))
            i++
        }
        return ModuleTableData(mustRows, selectedRows)
    }

    /**
     * 与 Java `String.split(",")` 语义一致：丢弃末尾的空串
     */
    private fun splitByComma(str: String): List<String> = str.split(",").dropLastWhile { it.isEmpty() }

    @JvmRecord
    data class ModuleTableData(val mustRows: List<Array<Any?>>, val selectedRows: List<Array<Any?>>)

    @JvmStatic
    fun snapshotTableSelections(model: TableModel): Map<String, Boolean> {
        val selections = HashMap<String, Boolean>(model.rowCount)
        for (row in 0 until model.rowCount) {
            val name = model.getValueAt(row, 2)
            if (name != null) {
                selections[name.toString()] = model.getValueAt(row, 1) == true
            }
        }
        return selections
    }

    @JvmStatic
    fun mergeUnappliedSelections(
        freshData: ModuleTableData,
        mustSelections: Map<String, Boolean>?,
        startSelections: Map<String, Boolean>?
    ): ModuleTableData {
        if (mustSelections.isNullOrEmpty() && startSelections.isNullOrEmpty()) {
            return freshData
        }
        val mergedMust = ArrayList<Array<Any?>>(freshData.mustRows.size)
        for (row in freshData.mustRows) {
            val moduleName = row[2].toString()
            val checked = if (mustSelections != null && mustSelections.containsKey(moduleName)) {
                mustSelections.getValue(moduleName)
            } else {
                row[1] == true
            }
            mergedMust.add(arrayOf(row[0], checked, row[2]))
        }
        val mergedSel = ArrayList<Array<Any?>>(freshData.selectedRows.size)
        for (row in freshData.selectedRows) {
            val moduleName = row[2].toString()
            val checked = if (startSelections != null && startSelections.containsKey(moduleName)) {
                startSelections.getValue(moduleName)
            } else {
                row[1] == true
            }
            mergedSel.add(arrayOf(row[0], checked, row[2]))
        }
        return ModuleTableData(mergedMust, mergedSel)
    }

    /**
     * nc 模块名称
     *
     * @param module module
     * @return String
     */
    private fun getNCModuleName(module: File): String? {
        var ncModuleName: String? = null
        val moduleFilePath = module.path + File.separator + "META-INF" + File.separator + "module.xml"
        try {
            val file = File(moduleFilePath)
            if (file.exists()) {
                val doc: Document = FileInputStream(file).use { XmlUtil.parse(it) }
                val root = doc.documentElement
                ncModuleName = root.getAttribute("name")
            }
        } catch (e: Exception) {
            //抛错就认为不是nc项目
        }
        return ncModuleName
    }

    @JvmStatic
    fun setAllCheckState(table: JTable, checked: Boolean) {
        val model = table.model
        if (model is BulkTableModel) {
            model.setBooleanColumn(1, checked)
            return
        }
        val rowCount = table.rowCount
        for (i in 0 until rowCount) {
            table.model.setValueAt(checked, i, 1)
        }
    }

    @JvmStatic
    @Throws(BusinessException::class)
    fun saveModuleConfig(project: Project?, mustModel: TableModel, selModel: TableModel) {
        val environment: UapProjectEnvironment = UapProjectEnvironment.getInstance(project) ?: return
        val oldMust: String? = environment.must_modules
        val oldEx: String? = environment.ex_modules
        val selection = collectModuleSelection(mustModel, selModel)
        if ((oldMust ?: "") != selection.mustModules) {
            environment.must_modules = selection.mustModules
        }
        if ((oldEx ?: "") != selection.excludedModules) {
            environment.ex_modules = selection.excludedModules
            CreatApplicationConfigurationUtil.update(project)
        }
    }

    @JvmStatic
    fun collectModuleSelection(mustModel: TableModel, selectedModel: TableModel): ModuleSelection {
        val mustNames = HashSet<String>()
        val mustModules = ArrayList<String>()
        for (row in 0 until mustModel.rowCount) {
            if (mustModel.getValueAt(row, 1) == true) {
                val value: Any? = mustModel.getValueAt(row, 2)
                val moduleName = value.toString()
                mustNames.add(moduleName)
                mustModules.add(moduleName)
            }
        }
        val excludedModules = ArrayList<String>()
        for (row in 0 until selectedModel.rowCount) {
            val value: Any? = selectedModel.getValueAt(row, 2)
            val moduleName = value.toString()
            val selected = selectedModel.getValueAt(row, 1) == true
            if (!selected && !mustNames.contains(moduleName)) {
                excludedModules.add(moduleName)
            }
        }
        return ModuleSelection(mustModules.joinToString(","), excludedModules.joinToString(","))
    }

    @JvmRecord
    data class ModuleSelection(val mustModules: String, val excludedModules: String)
}
