package com.tanner.actionsearch

import com.tanner.actionsearch.entity.Action
import com.tanner.base.XmlUtil
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import java.io.InputStream

object ActionXmlParser {

    @JvmStatic
    @Throws(Exception::class)
    fun parse(file: File): List<Action> {
        return parseDocument(XmlUtil.parse(file))
    }

    @JvmStatic
    @Throws(Exception::class)
    fun parse(inputStream: InputStream): List<Action> {
        return parseDocument(XmlUtil.parse(inputStream))
    }

    private fun parseDocument(document: Document): List<Action> {
        val nodes = document.getElementsByTagName("action")
        val actions = ArrayList<Action>(nodes.length)
        for (index in 0 until nodes.length) {
            val element = nodes.item(index) as? Element ?: continue
            val name = value(element, "name")
            val label = value(element, "label")
            var clazz = value(element, "class")
            if (clazz.isBlank()) {
                clazz = value(element, "clazz")
            }
            actions.add(Action(name, label, clazz))
        }
        return actions
    }

    private fun value(element: Element, name: String): String {
        if (element.hasAttribute(name)) {
            return element.getAttribute(name).trim { it <= ' ' }
        }
        val children = element.getElementsByTagName(name)
        if (children.length == 0) {
            return ""
        }
        return children.item(0).textContent.trim { it <= ' ' }
    }
}
