package com.tanner.base

/**
 * nc类路径定义
 */
object ClassPathConstantUtil {

    const val PATH_NAME_ANT: String = "Ant_Library"
    const val PATH_NAME_PRODUCT: String = "Product_Common_Library"
    const val PATH_NAME_MIDDLEWARE: String = "Middleware_Library"
    const val PATH_NAME_FRAMEWORK: String = "Framework_Library"
    const val PATH_NAME_PUBLIC: String = "Module_Public_Library"
    const val PATH_NAME_CLIENT: String = "Module_Client_Library"
    const val PATH_NAME_PRIVATE: String = "Module_Private_Library"
    const val PATH_NAME_LANG: String = "Module_Lang_Library"
    const val PATH_NAME_NCCLOUD: String = "NCCloud_Library"
    const val PATH_NAME_EJB: String = "Generated_EJB"
    const val PATH_NAME_RESOURCES: String = "resources"

    @JvmField
    var libPathMap: MutableMap<String, String> = HashMap()

    /**
     * nc 类路径顺序：NCCloud_Library 优先于 Product_Common_Library，
     * 保证零侵入模式下选中目标 Web 应用的 WEB-INF/{classes,lib}（及 external/classes 补丁）
     * 优先于历史迁移到 external/lib 的公共 JAR。
     */
    @JvmStatic
    fun getNCLibrary(): MutableList<String> {
        val ncLibraries = ArrayList<String>()
        ncLibraries.add(PATH_NAME_ANT)
        ncLibraries.add(PATH_NAME_NCCLOUD)
        ncLibraries.add(PATH_NAME_PRODUCT)
        ncLibraries.add(PATH_NAME_MIDDLEWARE)
        ncLibraries.add(PATH_NAME_FRAMEWORK)
        ncLibraries.add(PATH_NAME_PUBLIC)
        ncLibraries.add(PATH_NAME_CLIENT)
        ncLibraries.add(PATH_NAME_PRIVATE)
        ncLibraries.add(PATH_NAME_LANG)
        ncLibraries.add(PATH_NAME_EJB)
        ncLibraries.add(PATH_NAME_RESOURCES)
        return ncLibraries
    }
}
