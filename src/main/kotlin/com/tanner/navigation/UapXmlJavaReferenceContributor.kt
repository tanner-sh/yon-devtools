package com.tanner.navigation

import com.intellij.openapi.util.TextRange
import com.intellij.patterns.PlatformPatterns
import com.intellij.psi.ElementManipulators
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiReference
import com.intellij.psi.PsiReferenceBase
import com.intellij.psi.PsiReferenceContributor
import com.intellij.psi.PsiReferenceProvider
import com.intellij.psi.PsiReferenceRegistrar
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.xml.XmlAttribute
import com.intellij.psi.xml.XmlAttributeValue
import com.intellij.psi.xml.XmlTag
import com.intellij.util.ProcessingContext

/**
 * Provides native Java class references (`Cmd/Ctrl+Click`, Find Usages, and Refactor Rename/Move)
 * inside UAP / NCC configuration files:
 * - NCC Action XML (`<clazz>com.example.DemoAction</clazz>`)
 * - UPM service descriptors (`<interface>...</interface>`, `<implementation>...</implementation>`)
 * - REST descriptors (`<resource classname="...">` or `<classname>...</classname>`)
 */
class UapXmlJavaReferenceContributor : PsiReferenceContributor() {

    companion object {
        private val CLASS_TAG_NAMES = setOf("clazz", "interface", "implementation", "classname")
        private val CLASS_ATTR_NAMES = setOf("classname")
        private val JAVA_FQN_REGEX = Regex("^[a-zA-Z_\$][a-zA-Z\\d_\$]*(\\.[a-zA-Z_\$][a-zA-Z\\d_\$]*)+$")
    }

    override fun registerReferenceProviders(registrar: PsiReferenceRegistrar) {
        registrar.registerReferenceProvider(
            PlatformPatterns.psiElement(XmlTag::class.java),
            object : PsiReferenceProvider() {
                override fun getReferencesByElement(
                    element: PsiElement,
                    context: ProcessingContext
                ): Array<PsiReference> {
                    val tag = element as? XmlTag ?: return PsiReference.EMPTY_ARRAY
                    if (tag.localName !in CLASS_TAG_NAMES || tag.subTags.isNotEmpty()) {
                        return PsiReference.EMPTY_ARRAY
                    }
                    val valueRange = ElementManipulators.getValueTextRange(tag)
                    if (valueRange.isEmpty || valueRange.endOffset > tag.textLength) {
                        return PsiReference.EMPTY_ARRAY
                    }
                    val raw = valueRange.substring(tag.text)
                    val fqn = raw.trim()
                    if (!JAVA_FQN_REGEX.matches(fqn)) {
                        return PsiReference.EMPTY_ARRAY
                    }
                    val trimOffset = raw.indexOf(fqn)
                    val exactRange = TextRange.from(valueRange.startOffset + trimOffset, fqn.length)
                    return arrayOf(UapJavaClassPsiReference(tag, exactRange, fqn))
                }
            }
        )

        registrar.registerReferenceProvider(
            PlatformPatterns.psiElement(XmlAttributeValue::class.java),
            object : PsiReferenceProvider() {
                override fun getReferencesByElement(
                    element: PsiElement,
                    context: ProcessingContext
                ): Array<PsiReference> {
                    val attrValue = element as? XmlAttributeValue ?: return PsiReference.EMPTY_ARRAY
                    val attr = attrValue.parent as? XmlAttribute ?: return PsiReference.EMPTY_ARRAY
                    if (attr.localName !in CLASS_ATTR_NAMES) {
                        return PsiReference.EMPTY_ARRAY
                    }
                    val valueRange = ElementManipulators.getValueTextRange(attrValue)
                    if (valueRange.isEmpty || valueRange.endOffset > attrValue.textLength) {
                        return PsiReference.EMPTY_ARRAY
                    }
                    val raw = valueRange.substring(attrValue.text)
                    val fqn = raw.trim()
                    if (!JAVA_FQN_REGEX.matches(fqn)) {
                        return PsiReference.EMPTY_ARRAY
                    }
                    val trimOffset = raw.indexOf(fqn)
                    val exactRange = TextRange.from(valueRange.startOffset + trimOffset, fqn.length)
                    return arrayOf(UapJavaClassPsiReference(attrValue, exactRange, fqn))
                }
            }
        )
    }

    private class UapJavaClassPsiReference(
        element: PsiElement,
        rangeInElement: TextRange,
        private val qualifiedClassName: String
    ) : PsiReferenceBase<PsiElement>(element, rangeInElement, true) {

        override fun resolve(): PsiElement? {
            val project = element.project
            if (project.isDisposed) {
                return null
            }
            return JavaPsiFacade.getInstance(project)
                .findClass(qualifiedClassName, GlobalSearchScope.allScope(project))
        }

        override fun handleElementRename(newElementName: String): PsiElement {
            val pkgPrefix = qualifiedClassName.substringBeforeLast('.', missingDelimiterValue = "")
            val updatedFqn = if (pkgPrefix.isEmpty()) newElementName else "$pkgPrefix.$newElementName"
            return ElementManipulators.handleContentChange(element, rangeInElement, updatedFqn) ?: element
        }

        override fun bindToElement(target: PsiElement): PsiElement {
            if (target is PsiClass) {
                val newFqn = target.qualifiedName
                if (!newFqn.isNullOrBlank()) {
                    return ElementManipulators.handleContentChange(element, rangeInElement, newFqn) ?: element
                }
            }
            return super.bindToElement(target)
        }
    }
}
