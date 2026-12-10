package com.tanner.base

import org.w3c.dom.Document
import java.io.File
import java.io.InputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilder
import javax.xml.parsers.DocumentBuilderFactory

object XmlUtil {

    @JvmStatic
    @Throws(Exception::class)
    fun parse(file: File): Document {
        return newDocumentBuilder().parse(file)
    }

    @JvmStatic
    @Throws(Exception::class)
    fun parse(inputStream: InputStream): Document {
        return newDocumentBuilder().parse(inputStream)
    }

    /**
     * Parses legacy XML that declares a DOCTYPE without allowing the parser to
     * load external DTDs or expand external entities.
     */
    @JvmStatic
    @Throws(Exception::class)
    fun parseWithRestrictedDoctype(inputStream: InputStream): Document {
        return newDocumentBuilder(true).parse(inputStream)
    }

    @JvmStatic
    @Throws(Exception::class)
    fun newDocumentBuilder(): DocumentBuilder {
        return newDocumentBuilder(false)
    }

    @Throws(Exception::class)
    private fun newDocumentBuilder(allowDoctype: Boolean): DocumentBuilder {
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", !allowDoctype)
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        factory.isXIncludeAware = false
        factory.isExpandEntityReferences = false
        return factory.newDocumentBuilder()
    }
}
