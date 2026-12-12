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

        java.util.List<String> deleteWithReinsertSqls = ScriptExportTool.buildDeleteSqlsForConfig(
                items, "NODE_A", false, true, java.util.Set.of("BT_REINSERT"), java.util.Set.of("QT_REINSERT"));
        java.util.List<String> deleteOnlySqls = ScriptExportTool.buildDeleteSqlsForConfig(
                items, "NODE_A", false, true);
        assertEquals(items.size(), deleteWithReinsertSqls.size());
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
        assertTrue(
                "DELETE+INSERT must keep strict shared-template protection in DELETE without widening DELETE scope",
                deleteWithReinsertSqls.get(idxBillTemplet).contains("funnode <> 'NODE_A'")
                        && !deleteWithReinsertSqls.get(idxBillTemplet).contains("or pk_billtemplet in")
        );
        assertTrue(
                "DELETE+INSERT query template must keep strict shared-template protection in DELETE",
                deleteWithReinsertSqls.get(idxQueryTemplet).contains("funnode <> 'NODE_A'")
                        && !deleteWithReinsertSqls.get(idxQueryTemplet).contains("or id in")
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    public void generatesConditionalNotExistsInsertsForSharedTemplatesAcrossMasterAndChildTables() throws Exception {
        java.util.List<java.util.Map<String, String>> allItems;
        try (java.io.InputStream in = getClass().getResourceAsStream("/config/heavyNodeCode.yaml")) {
            org.junit.Assert.assertNotNull(in);
            allItems = (java.util.List<java.util.Map<String, String>>) com.tanner.base.SafeYamlCodec.load(in);
        }
        java.util.List<java.util.Map<String, String>> billItems = allItems.stream()
                .filter(m -> java.util.List.of("pub_billtemplet_b", "pub_billtemplet_t", "pub_billtemplet", "pub_systemplate")
                        .contains(m.get("tableName")))
                .toList();

        // Mock connection returning 1 row per table (T1 for billtemplet & children, (A, T1) for pub_systemplate)
        java.sql.Connection oracleConn = mockTemplateConnection("Oracle");
        java.util.List<String> oracleSqls = ScriptExportTool.buildExportSqls(oracleConn, billItems, "A", 0, false);
        assertEquals(8, oracleSqls.size()); // 4 deletes + 4 inserts
        // Inserts 4, 5, 6 (pub_billtemplet_b, _t, pub_billtemplet) must use WHERE NOT EXISTS (... pub_billtemplet ...) with FROM DUAL
        for (int i = 4; i <= 6; i++) {
            String ins = oracleSqls.get(i);
            assertTrue("Oracle template insert must use FROM DUAL: " + ins, ins.contains("from dual"));
            assertTrue("Template insert must guard against existing shared master PK: " + ins,
                    ins.contains("where not exists (select 1 from pub_billtemplet where pk_billtemplet = 'T1')"));
        }
        // pub_systemplate assignment insert is unconditional VALUES (...)
        assertTrue(oracleSqls.get(7).contains("values ('A','T1',0,0)"));

        // MySQL / generic SQL dialect uses FROM (SELECT 1) t_dual
        java.sql.Connection mysqlConn = mockTemplateConnection("MySQL");
        java.util.List<String> mysqlSqls = ScriptExportTool.buildExportSqls(mysqlConn, billItems, "A", 0, false);
        assertEquals(8, mysqlSqls.size());
        for (int i = 4; i <= 6; i++) {
            String ins = mysqlSqls.get(i);
            assertTrue("Non-Oracle template insert must use FROM (SELECT 1) t_dual: " + ins,
                    ins.contains("from (select 1) t_dual"));
            assertTrue(ins.contains("where not exists (select 1 from pub_billtemplet where pk_billtemplet = 'T1')"));
        }
    }

    private static java.sql.Connection mockTemplateConnection(String productName) {
        java.sql.DatabaseMetaData meta = (java.sql.DatabaseMetaData) java.lang.reflect.Proxy.newProxyInstance(
                ScriptExportToolTest.class.getClassLoader(),
                new Class[]{java.sql.DatabaseMetaData.class},
                (p, m, a) -> "getDatabaseProductName".equals(m.getName()) ? productName : null
        );
        return (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(
                ScriptExportToolTest.class.getClassLoader(),
                new Class[]{java.sql.Connection.class},
                (p, m, a) -> {
                    if ("getMetaData".equals(m.getName())) return meta;
                    if ("prepareStatement".equals(m.getName())) {
                        String sql = (String) a[0];
                        boolean isSysTemplate = sql.contains("from pub_systemplate ");
                        boolean isChildB = sql.contains("from pub_billtemplet_b ");
                        boolean isChildT = sql.contains("from pub_billtemplet_t ");
                        String[] cols = isSysTemplate
                                ? new String[]{"funnode", "templateid", "tempstyle", "dr"}
                                : (isChildB || isChildT)
                                ? new String[]{"pk_item", "pk_billtemplet"}
                                : new String[]{"pk_billtemplet", "nodecode", "pk_billtypecode", "dr"};
                        int[] types = isSysTemplate
                                ? new int[]{java.sql.Types.VARCHAR, java.sql.Types.VARCHAR, java.sql.Types.INTEGER, java.sql.Types.INTEGER}
                                : (isChildB || isChildT)
                                ? new int[]{java.sql.Types.VARCHAR, java.sql.Types.VARCHAR}
                                : new int[]{java.sql.Types.VARCHAR, java.sql.Types.VARCHAR, java.sql.Types.VARCHAR, java.sql.Types.INTEGER};
                        Object[] vals = isSysTemplate
                                ? new Object[]{"A", "T1", 0, 0}
                                : isChildB
                                ? new Object[]{"B1", "T1"}
                                : isChildT
                                ? new Object[]{"TAB1", "T1"}
                                : new Object[]{"T1", "B", "B", 0};
                        java.sql.ResultSetMetaData rsMeta = (java.sql.ResultSetMetaData) java.lang.reflect.Proxy.newProxyInstance(
                                ScriptExportToolTest.class.getClassLoader(),
                                new Class[]{java.sql.ResultSetMetaData.class},
                                (rp, rm, ra) -> switch (rm.getName()) {
                                    case "getColumnCount" -> cols.length;
                                    case "getColumnLabel" -> cols[(Integer) ra[0] - 1];
                                    case "getColumnType" -> types[(Integer) ra[0] - 1];
                                    default -> null;
                                }
                        );
                        boolean[] consumed = new boolean[]{false};
                        java.sql.ResultSet rs = (java.sql.ResultSet) java.lang.reflect.Proxy.newProxyInstance(
                                ScriptExportToolTest.class.getClassLoader(),
                                new Class[]{java.sql.ResultSet.class},
                                (rp, rm, ra) -> switch (rm.getName()) {
                                    case "getMetaData" -> rsMeta;
                                    case "next" -> {
                                        if (!consumed[0]) {
                                            consumed[0] = true;
                                            yield true;
                                        }
                                        yield false;
                                    }
                                    case "getObject" -> vals[(Integer) ra[0] - 1];
                                    case "close" -> null;
                                    default -> null;
                                }
                        );
                        return java.lang.reflect.Proxy.newProxyInstance(
                                ScriptExportToolTest.class.getClassLoader(),
                                new Class[]{java.sql.PreparedStatement.class},
                                (sp, sm, sa) -> switch (sm.getName()) {
                                    case "executeQuery" -> rs;
                                    case "close", "setObject", "setQueryTimeout" -> null;
                                    default -> null;
                                }
                        );
                    }
                    return null;
                }
        );
    }
}
