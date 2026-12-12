package com.tanner.datadictionary.tool;

import com.tanner.base.BusinessException;
import com.tanner.datadictionary.entity.AggTable;
import com.tanner.datadictionary.entity.ColumnInfo;
import com.tanner.datadictionary.entity.TableInfo;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class DictionaryRendererTest {
    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private AggTable sampleTable() {
        AggTable table = new AggTable();
        table.setTableInfo(new TableInfo("用户表", "用户基础信息<script>"));
        table.setColumnInfoList(List.of(new ColumnInfo(
                1, "状态", "varchar(50)", "Y", "A&B", "状态说明", "0=启用\n1=停用")));
        return table;
    }

    @Test
    public void singleTableUsesPrintableGridWithoutDirectoryPage() throws Exception {
        List<AggTable> tables = List.of(sampleTable());
        String html = new DictionaryRenderer(tables).renderHtml();
        assertFalse(html.contains("<nav>"));
        assertTrue(html.contains("size: A4 landscape"));
        assertTrue(html.contains("display: table-header-group"));
        assertTrue(html.contains("tr { break-inside: avoid; }"));
        assertTrue(html.contains("white-space: pre-wrap"));
        assertTrue(html.contains("<thead><tr><th>序号</th>"));
        assertTrue(html.contains("<td>0=启用\n1=停用</td>"));
        assertTrue(html.contains("A&amp;B"));
        assertTrue(html.contains("用户基础信息&lt;script&gt;"));
        assertFalse(html.contains("<script>"));
        Path dir = temporaryFolder.getRoot().toPath();
        DataDictionaryExportTool.write(tables, dir, "html");
        assertEquals(html, Files.readString(dir.resolve("datadictionary.html")));
    }

    @Test
    public void multipleTablesHaveDistinctDirectoryTargets() {
        AggTable repeated = sampleTable();
        DictionaryRenderer renderer = new DictionaryRenderer(List.of(repeated, repeated));
        String html = renderer.renderHtml();
        String md = renderer.renderMarkdown();
        assertTrue(html.contains("<nav>"));
        for (int i = 1; i <= 2; i++) {
            assertTrue(md.contains("](#tbl-" + i + ")"));
            assertTrue(md.contains("<a id=\"tbl-" + i + "\"></a>"));
            assertTrue(md.contains("## " + i + ". 用户表"));
            assertTrue(html.contains("href=\"#tbl-" + i + "\""));
            assertTrue(html.contains("<section id=\"tbl-" + i + "\">"));
        }
        assertFalse(html.contains("<script>"));
    }

    @Test
    public void bothRenderersUseTheSameOrderAndBlankCellsWithoutChangingTheInput() {
        AggTable table = sampleTable();
        ColumnInfo later = new ColumnInfo(9, "state", "NUMBER", "Y", null, "A|B", "0=关\r\n1=开");
        ColumnInfo first = new ColumnInfo(2, "id", "NUMBER", "N", null, null, null);
        table.setColumnInfoList(List.of(later, first));
        DictionaryRenderer renderer = new DictionaryRenderer(List.of(table));
        String html = renderer.renderHtml();
        String md = renderer.renderMarkdown();
        assertTrue(md.contains("|序号|列名|类型|可空|默认值|注释|枚举|"));
        assertTrue(md.contains("|2|id|NUMBER|N||||\n|9|state|NUMBER|Y||A\\|B|0=关<br>1=开|"));
        assertFalse(md.contains("<script>"));
        assertFalse(md.contains("# 数据字典目录"));
        assertTrue(html.contains("<td>2</td><td>id</td><td>NUMBER</td><td>N</td><td></td><td></td><td></td>"));
        assertTrue(html.indexOf("<td>id</td>") < html.indexOf("<td>state</td>"));
        assertTrue(html.contains("<td>A|B</td><td>0=关\r\n1=开</td>"));
        assertEquals(later, table.getColumnInfoList().get(0));
    }

    @Test
    public void unsupportedFormatDoesNotCreateAnOutputFile() {
        Path dir = temporaryFolder.getRoot().toPath();
        assertThrows(IllegalArgumentException.class,
                () -> DataDictionaryExportTool.write(List.of(sampleTable()), dir, "csv"));
        assertFalse(Files.exists(dir.resolve("datadictionary.csv")));
    }

    @Test
    public void unavailableJcefKeepsExistingPdfAndDoesNotSilentlyCreateHtml() throws Exception {
        Path dir = temporaryFolder.getRoot().toPath();
        Path pdf = Files.writeString(dir.resolve("datadictionary.pdf"), "original");
        BusinessException error = assertThrows(BusinessException.class,
                () -> DataDictionaryExportTool.write(List.of(sampleTable()), dir, "pdf"));
        assertTrue(error.getMessage().contains("HTML"));
        assertEquals("original", Files.readString(pdf));
        assertFalse(Files.exists(dir.resolve("datadictionary.html")));
    }
}
