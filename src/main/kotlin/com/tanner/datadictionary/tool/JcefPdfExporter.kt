package com.tanner.datadictionary.tool

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import com.tanner.base.BusinessException
import com.tanner.datadictionary.entity.AggTable
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.misc.CefPdfPrintSettings
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Renders Data Dictionary PDFs using IntelliJ IDEA's built-in JCEF (Chromium) browser engine
 * (`printToPDF`), eliminating both `openpdf` (2.2 MB) and bundled TTF font assets (17.7 MB).
 * Includes a pure-JDK PDF 1.4 CJK fallback for headless environments where JCEF is disabled.
 */
object JcefPdfExporter {

    @JvmStatic
    @Throws(Exception::class)
    fun exportDataDictionaryPdf(aggTables: List<AggTable>, outputPdfPath: Path) {
        Files.createDirectories(outputPdfPath.parent)
        val html = renderPrintableHtml(aggTables)
        if (isJcefPdfAvailable()) {
            printHtmlViaJcef(html, outputPdfPath)
        } else {
            writeHeadlessFallbackPdf(aggTables, outputPdfPath)
        }
    }

    @JvmStatic
    fun isJcefPdfAvailable(): Boolean {
        val app = ApplicationManager.getApplication() ?: return false
        if (app.isDisposed || app.isUnitTestMode) return false
        return runCatching { JBCefApp.isSupported() }.getOrDefault(false)
    }

    @JvmStatic
    fun renderPrintableHtml(aggTableList: List<AggTable>): String {
        val sb = StringBuilder(aggTableList.size * 1024 + 2048)
        sb.append(
            """
            <!doctype html>
            <html lang="zh-CN">
            <head>
              <meta charset="UTF-8">
              <title>数据字典</title>
              <style>
                @page {
                  size: A4 landscape;
                  margin: 14mm 12mm;
                }
                body {
                  font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", "Microsoft YaHei", "Noto Sans CJK SC", sans-serif;
                  font-size: 11px;
                  color: #1f2328;
                  line-height: 1.45;
                  margin: 0;
                }
                h1 {
                  font-size: 20px;
                  margin: 0 0 12px 0;
                  padding-bottom: 6px;
                  border-bottom: 2px solid #2f6fed;
                }
                .toc {
                  margin-bottom: 20px;
                  page-break-after: always;
                }
                .toc-list {
                  list-style: none;
                  padding: 0;
                  margin: 0;
                  columns: 2;
                  column-gap: 28px;
                }
                .toc-list li {
                  padding: 3px 0;
                  break-inside: avoid;
                }
                .toc-list a {
                  color: #0969da;
                  text-decoration: none;
                }
                .table-section {
                  margin-bottom: 20px;
                  page-break-inside: avoid;
                }
                h2 {
                  font-size: 14px;
                  margin: 14px 0 6px 0;
                  color: #1f2328;
                }
                .table-comment {
                  color: #57606a;
                  font-weight: normal;
                  margin-left: 8px;
                }
                table {
                  width: 100%;
                  border-collapse: collapse;
                  table-layout: fixed;
                }
                thead {
                  display: table-header-group;
                }
                th, td {
                  border: 1px solid #d0d7de;
                  padding: 5px 7px;
                  text-align: left;
                  word-wrap: break-word;
                  overflow-wrap: anywhere;
                }
                th {
                  background-color: #f3f6fa;
                  font-weight: 600;
                }
                tr:nth-child(even) td {
                  background-color: #fafbfc;
                }
                .col-seq { width: 5%; text-align: center; }
                .col-name { width: 17%; font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; }
                .col-type { width: 13%; font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; }
                .col-null { width: 6%; text-align: center; }
                .col-def { width: 11%; }
                .col-comment { width: 28%; }
                .col-enum { width: 20%; }
              </style>
            </head>
            <body>
              <div class="toc">
                <h1>数据字典目录</h1>
                <ul class="toc-list">
            """.trimIndent()
        ).append('\n')

        for ((idx, agg) in aggTableList.withIndex()) {
            val info = agg.tableInfo
            val anchorId = "tbl-${idx + 1}"
            val tableName = escapeHtml(info?.tableName)
            val comment = info?.comment?.takeIf { it.isNotBlank() }?.let { " (${escapeHtml(it)})" }.orEmpty()
            sb.append("      <li><a href=\"#$anchorId\">${idx + 1}. $tableName$comment</a></li>\n")
        }
        sb.append("    </ul>\n  </div>\n")

        for ((idx, agg) in aggTableList.withIndex()) {
            val info = agg.tableInfo
            val anchorId = "tbl-${idx + 1}"
            val tableName = escapeHtml(info?.tableName)
            val comment = info?.comment?.takeIf { it.isNotBlank() }
                ?.let { "<span class=\"table-comment\">${escapeHtml(it)}</span>" }
                .orEmpty()
            sb.append("  <div class=\"table-section\" id=\"$anchorId\">\n")
            sb.append("    <h2>${idx + 1}. $tableName$comment</h2>\n")
            sb.append("    <table>\n")
            sb.append("      <thead><tr>")
            sb.append("<th class=\"col-seq\">序列</th>")
            sb.append("<th class=\"col-name\">列名</th>")
            sb.append("<th class=\"col-type\">类型</th>")
            sb.append("<th class=\"col-null\">可空</th>")
            sb.append("<th class=\"col-def\">默认值</th>")
            sb.append("<th class=\"col-comment\">注释</th>")
            sb.append("<th class=\"col-enum\">枚举</th>")
            sb.append("</tr></thead>\n      <tbody>\n")

            for (col in agg.columnInfoList.orEmpty()) {
                sb.append("        <tr>")
                sb.append("<td class=\"col-seq\">${col.columnId ?: ""}</td>")
                sb.append("<td class=\"col-name\">${escapeHtml(col.columnName)}</td>")
                sb.append("<td class=\"col-type\">${escapeHtml(col.type)}</td>")
                sb.append("<td class=\"col-null\">${escapeHtml(col.nullAble)}</td>")
                sb.append("<td class=\"col-def\">${escapeHtml(col.defaultValue)}</td>")
                sb.append("<td class=\"col-comment\">${escapeHtml(col.comment)}</td>")
                sb.append("<td class=\"col-enum\">${escapeHtml(col.enumValue)}</td>")
                sb.append("</tr>\n")
            }
            sb.append("      </tbody>\n    </table>\n  </div>\n")
        }

        sb.append("</body>\n</html>\n")
        return sb.toString()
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
                        if (!frame.isMain) return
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
                        if (frame.isMain) {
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

    /**
     * Minimal zero-dependency PDF 1.4 writer using Adobe CJK CIDFont (`STSong-Light` / `UniGB-UCS2-H`)
     * so unit tests and headless Linux servers without JCEF still emit valid, readable Chinese PDFs.
     */
    @JvmStatic
    fun writeHeadlessFallbackPdf(aggTableList: List<AggTable>, outputPdfPath: Path) {
        val lines = ArrayList<String>()
        lines.add("数据字典 (Data Dictionary)")
        lines.add("")
        for ((idx, agg) in aggTableList.withIndex()) {
            val info = agg.tableInfo
            val header = "${idx + 1}. ${info?.tableName.orEmpty()} ${info?.comment.orEmpty()}".trim()
            lines.add(header)
            lines.add("序号 | 列名 | 类型 | 可空 | 默认值 | 注释 | 枚举")
            for (col in agg.columnInfoList.orEmpty()) {
                lines.add(
                    "${col.columnId ?: ""} | ${col.columnName.orEmpty()} | ${col.type.orEmpty()} | " +
                        "${col.nullAble.orEmpty()} | ${col.defaultValue.orEmpty()} | " +
                        "${col.comment.orEmpty()} | ${col.enumValue.orEmpty()}"
                )
            }
            lines.add("")
        }

        val linesPerPage = 32
        val pageChunks = if (lines.isEmpty()) listOf(emptyList()) else lines.chunked(linesPerPage)

        // Object IDs:
        // 1: Catalog, 2: Pages, 3: Type0 Font, 4: CIDFontType0
        // 5..(5 + 2*N - 1): Page_i, Content_i
        val totalObjects = 4 + pageChunks.size * 2
        val offsets = IntArray(totalObjects + 1)
        val out = ByteArrayOutputStream()

        fun writeAscii(text: String) {
            out.write(text.toByteArray(StandardCharsets.ISO_8859_1))
        }

        writeAscii("%PDF-1.4\n%\u00E2\u00E3\u00CF\u00D3\n")

        offsets[1] = out.size()
        writeAscii("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")

        val kidsRefs = pageChunks.indices.joinToString(" ") { "${5 + it * 2} 0 R" }
        offsets[2] = out.size()
        writeAscii("2 0 obj\n<< /Type /Pages /Kids [ $kidsRefs ] /Count ${pageChunks.size} >>\nendobj\n")

        offsets[3] = out.size()
        writeAscii(
            "3 0 obj\n<< /Type /Font /Subtype /Type0 /BaseFont /STSong-Light " +
                "/Encoding /UniGB-UCS2-H /DescendantFonts [ 4 0 R ] >>\nendobj\n"
        )

        offsets[4] = out.size()
        writeAscii(
            "4 0 obj\n<< /Type /Font /Subtype /CIDFontType0 /BaseFont /STSong-Light " +
                "/CIDSystemInfo << /Registry (Adobe) /Ordering (GB1) /Supplement 4 >> >>\nendobj\n"
        )

        for ((pageIdx, pageLines) in pageChunks.withIndex()) {
            val pageObjId = 5 + pageIdx * 2
            val contentObjId = pageObjId + 1

            val streamContent = buildString {
                append("BT\n/F1 10 Tf\n36 555 Td\n15 TL\n")
                for (line in pageLines) {
                    append('<').append(encodeUtf16BeHex(line)).append("> Tj T*\n")
                }
                append("ET\n")
            }
            val streamBytes = streamContent.toByteArray(StandardCharsets.ISO_8859_1)

            offsets[pageObjId] = out.size()
            writeAscii(
                "$pageObjId 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 842 595] " +
                    "/Resources << /Font << /F1 3 0 R >> >> /Contents $contentObjId 0 R >>\nendobj\n"
            )

            offsets[contentObjId] = out.size()
            writeAscii("$contentObjId 0 obj\n<< /Length ${streamBytes.size} >>\nstream\n")
            out.write(streamBytes)
            writeAscii("endstream\nendobj\n")
        }

        val xrefOffset = out.size()
        writeAscii("xref\n0 ${totalObjects + 1}\n")
        writeAscii("0000000000 65535 f \n")
        for (id in 1..totalObjects) {
            writeAscii(String.format("%010d 00000 n \n", offsets[id]))
        }
        writeAscii("trailer\n<< /Size ${totalObjects + 1} /Root 1 0 R >>\nstartxref\n$xrefOffset\n%%EOF\n")

        Files.write(outputPdfPath, out.toByteArray())
    }

    @JvmStatic
    fun encodeUtf16BeHex(text: String): String {
        val bytes = text.toByteArray(StandardCharsets.UTF_16BE)
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            sb.append(String.format("%02X", b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    private fun escapeHtml(value: String?): String {
        if (value.isNullOrEmpty()) return ""
        return value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;")
    }
}
