package com.tanner.script.export.util;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ScriptExportToolTest {

    @Test
    public void buildsDeleteStatementWithCaseInsensitiveFrom() throws Exception {
        assertEquals("delete FROM demo WHERE code = 'O''Reilly';",
                ScriptExportTool.buildDeleteStatement(
                        "SELECT 'from literal' AS label FROM demo WHERE code = ?",
                        "O'Reilly", false));
        assertEquals("delete FROM demo WHERE note = '?' AND code = 'A';",
                ScriptExportTool.buildDeleteStatement(
                        "SELECT * FROM demo WHERE note = '?' AND code = ?", "A", false));
        assertEquals("delete from demo where code = 'A';\ngo\n",
                ScriptExportTool.buildDeleteStatement(
                        "select * from demo where code = ?", "A", true));
    }

    @Test
    public void rejectsQueryWithoutFromClause() throws Exception {
        try {
            ScriptExportTool.buildDeleteStatement("select 1", "A", false);
            fail("Missing FROM should fail");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("缺少 FROM"));
        }
    }

    @Test
    public void countsOnlyUnquotedSqlPlaceholders() {
        assertEquals(2, ScriptExportTool.countSqlPlaceholders(
                "select '?' as literal from demo where a = ? and b = \"?\" and c = ?"));
        assertEquals(1, ScriptExportTool.countSqlPlaceholders(
                "select 'it''s ?' from demo where code = ?"));
    }

    @Test
    public void selectsLightNodeConfigByNccVersion() {
        assertEquals("lightNodeCode_ncc2005.yaml",
                ScriptExportTool.selectLightNodeConfig("ncc2005"));
        assertEquals("lightNodeCode_ncc2005.yaml",
                ScriptExportTool.selectLightNodeConfig("ncc2111"));
        assertEquals("lightNodeCode.yaml",
                ScriptExportTool.selectLightNodeConfig("ncc1909"));
        assertEquals("lightNodeCode.yaml",
                ScriptExportTool.selectLightNodeConfig("nc65"));
        assertEquals("lightNodeCode.yaml",
                ScriptExportTool.selectLightNodeConfig(null));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void deletesBillAndQueryTemplatesBeforeSystemplateAndProtectsSharedTemplatesOnDeleteOnly() throws Exception {
        java.util.List<java.util.Map<String, String>> items;
        try (java.io.InputStream in = getClass().getResourceAsStream("/config/heavyNodeCode.yaml")) {
            org.junit.Assert.assertNotNull(in);
            items = (java.util.List<java.util.Map<String, String>>) com.tanner.base.SafeYamlCodec.load(in);
        }

        java.util.List<String> tableOrder = items.stream()
                .map(m -> m.get("tableName"))
                .toList();
        int idxSysTemplate = tableOrder.indexOf("pub_systemplate");
        int idxSysTemplateBase = tableOrder.indexOf("pub_systemplate_base");
        assertTrue(idxSysTemplate >= 0);
        assertTrue(idxSysTemplateBase >= 0);

        for (String templateTable : java.util.List.of(
                "pub_billtemplet_b",
                "pub_billtemplet_t",
                "pub_billtemplet",
                "pub_query_condition",
                "pub_query_templet")) {
            int idx = tableOrder.indexOf(templateTable);
            assertTrue(templateTable + " must exist in heavyNodeCode.yaml", idx >= 0);
            assertTrue(
                    templateTable + " must be deleted BEFORE pub_systemplate so subquery can resolve templateid",
                    idx < idxSysTemplate && idx < idxSysTemplateBase
            );
        }

        java.util.List<String> deleteThenInsertSqls = ScriptExportTool.buildDeleteSqlsForConfig(
                items, "NODE_A", false, false);
        java.util.List<String> deleteOnlySqls = ScriptExportTool.buildDeleteSqlsForConfig(
                items, "NODE_A", false, true);
        assertEquals(items.size(), deleteThenInsertSqls.size());
        assertEquals(items.size(), deleteOnlySqls.size());

        int idxBillTemplet = tableOrder.indexOf("pub_billtemplet");
        int idxQueryTemplet = tableOrder.indexOf("pub_query_templet");
        assertTrue(
                "DELETE-only pub_billtemplet must guard templates still referenced by other nodes",
                deleteOnlySqls.get(idxBillTemplet).contains("funnode <> 'NODE_A'")
        );
        assertTrue(
                "DELETE-only pub_query_templet must guard templates still referenced by other nodes",
                deleteOnlySqls.get(idxQueryTemplet).contains("funnode <> 'NODE_A'")
        );
        org.junit.Assert.assertFalse(
                "DELETE+INSERT pub_billtemplet delete step must cleanly replace exported templates without PK conflict",
                deleteThenInsertSqls.get(idxBillTemplet).contains("funnode <> 'NODE_A'")
        );
    }
}
