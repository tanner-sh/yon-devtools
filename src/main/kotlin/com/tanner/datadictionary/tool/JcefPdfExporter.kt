package com.tanner.datadictionary.tool

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.util.Disposer
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import com.tanner.base.BusinessException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.misc.CefPdfPrintSettings

object JcefPdfExporter {
    private val log = Logger.getInstance(JcefPdfExporter::class.java)

    fun export(html: String, outputPdfPath: Path) {
        if (!isJcefPdfAvailable()) {
            throw BusinessException("当前 IDE 无法使用 JCEF，请导出 HTML 后用浏览器打印为 PDF")
        }
        val target = outputPdfPath.toAbsolutePath()
        Files.createDirectories(target.parent)
        val tempPdf = Files.createTempFile(target.parent, ".datadictionary-", ".pdf")
        try {
            printHtmlViaJcef(html, tempPdf)
            Files.move(tempPdf, target, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tempPdf)
        }
    }

    fun isJcefPdfAvailable(): Boolean {
        val app = ApplicationManager.getApplication() ?: return false
        if (app.isDisposed || app.isUnitTestMode) return false
        return try {
            JBCefApp.isSupported().also {
                if (!it) log.warn("JBCefApp.isSupported() returned false for dictionary PDF export")
            }
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: RuntimeException) {
            log.warn("Cannot check JCEF availability", e)
            false
        } catch (e: LinkageError) {
            log.warn("JCEF runtime unavailable", e)
            false
        }
    }

    private fun printHtmlViaJcef(html: String, outputPdfPath: Path) {
        val tempHtml = Files.createTempFile("yon-devtools-datadict-", ".html")
        val doneFuture = CompletableFuture<Boolean>()
        var browserRef: JBCefBrowser? = null
        try {
            Files.writeString(tempHtml, html, StandardCharsets.UTF_8)
            val fileUrl = tempHtml.toUri().toString()

            ApplicationManager.getApplication().invokeAndWait {
                val browser = JBCefBrowser.createBuilder()
                    .setOffScreenRendering(true)
                    .build()
                browserRef = browser
                browser.jbCefClient.addLoadHandler(object : CefLoadHandlerAdapter() {
                    override fun onLoadEnd(cefBrowser: CefBrowser, frame: CefFrame, httpStatusCode: Int) {
                        if (!frame.isMain || !frame.url.endsWith("/${tempHtml.fileName}")) return
                        val settings = CefPdfPrintSettings().apply {
                            landscape = true
                            print_background = true
                            display_header_footer = false
                        }
                        cefBrowser.printToPDF(outputPdfPath.toAbsolutePath().toString(), settings) { _, ok ->
                            doneFuture.complete(ok)
                        }
                    }

                    override fun onLoadError(
                        cefBrowser: CefBrowser,
                        frame: CefFrame,
                        errorCode: org.cef.handler.CefLoadHandler.ErrorCode?,
                        errorText: String?,
                        failedUrl: String?
                    ) {
                        if (frame.isMain && failedUrl != "about:blank") {
                            doneFuture.completeExceptionally(
                                BusinessException("JCEF 渲染页面失败: ${errorText ?: errorCode}")
                            )
                        }
                    }
                }, browser.cefBrowser)
                browser.loadURL(fileUrl)
            }

            val success = doneFuture.get(90, TimeUnit.SECONDS)
            if (!success || !Files.isRegularFile(outputPdfPath) || Files.size(outputPdfPath) == 0L) {
                throw BusinessException("JCEF 打印 PDF 未生成有效文件: $outputPdfPath")
            }
        } finally {
            browserRef?.let { b ->
                ApplicationManager.getApplication().invokeLater { Disposer.dispose(b) }
            }
            runCatching { Files.deleteIfExists(tempHtml) }
        }
    }
}
