package com.tanner.datadictionary.tool;

import com.tanner.datadictionary.entity.AggTable;
import com.tanner.datadictionary.entity.ColumnInfo;
import com.tanner.datadictionary.entity.TableInfo;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class PdfBuilderTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void rendersPrintableJcefHtmlAndEmitsValidChinesePdfWithoutBundledFonts() throws Exception {
        AggTable table = new AggTable();
        table.setTableInfo(new TableInfo("用户表", "用户基础信息<script>"));
        table.setColumnInfoList(List.of(new ColumnInfo(
                1, "姓名", "varchar(50)", "Y", "", "中文姓名", "")));

        // 1. Verify JCEF HTML template escaping, landscape A4 print CSS, and TOC anchor links
        String html = JcefPdfExporter.renderPrintableHtml(List.of(table));
        assertTrue(html.contains("size: A4 landscape"));
        assertTrue(html.contains("href=\"#tbl-1\""));
        assertTrue(html.contains("用户表"));
        assertTrue(html.contains("用户基础信息&lt;script&gt;"));
        assertFalse(html.contains("<script>"));

        // 2. Verify PDF generation produces a valid PDF 1.4 document with UTF-16BE encoded Chinese text
        new PdfBuilder().build(List.of(table), temporaryFolder.getRoot().getPath());

        File pdf = new File(temporaryFolder.getRoot(), "datadictionary.pdf");
        assertTrue(pdf.isFile());
        byte[] bytes = Files.readAllBytes(pdf.toPath());
        String rawPdf = new String(bytes, StandardCharsets.ISO_8859_1);
        assertTrue(rawPdf.startsWith("%PDF-1.4"));
        assertTrue(rawPdf.contains("%%EOF"));
        String expectedChineseHex = JcefPdfExporter.encodeUtf16BeHex("用户表");
        assertTrue("PDF stream must contain UTF-16BE encoded Chinese table name",
                rawPdf.contains(expectedChineseHex));
    }
}
