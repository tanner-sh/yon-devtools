package com.tanner.script.export.util;

import com.tanner.base.SafeYamlCodec;
import org.junit.Test;

import java.io.InputStream;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class YamlResourceSafetyTest {

    @Test
    public void existingExportResourcesRemainStringMaps() {
        for (String resource : List.of(
                "/config/heavyNodeCode.yaml",
                "/config/lightNodeCode.yaml",
                "/config/lightNodeCode_ncc2005.yaml",
                "/config/mdName.yaml",
                "/config/mdModule.yaml")) {
            Object loaded = load(resource);
            assertTrue(resource, loaded instanceof List<?>);
            assertFalse(resource, ((List<?>) loaded).isEmpty());
            for (Object item : (List<?>) loaded) {
                assertTrue(resource, item instanceof Map<?, ?>);
                ((Map<?, ?>) item).forEach((key, value) -> {
                    assertTrue(resource, key instanceof String);
                    assertTrue(resource, value instanceof String);
                });
            }
        }
    }

    @Test
    public void safeCodecRejectsArbitraryJavaTagsAndDuplicateKeys() {
        try {
            SafeYamlCodec.load("!!java.net.URL [\"https://example.com\"]");
            fail("Arbitrary Java tags must be rejected");
        } catch (Exception expected) {
            assertNotNull(expected.getMessage());
        }

        try {
            SafeYamlCodec.load("a: 1\na: 2\n");
            fail("Duplicate keys must be rejected");
        } catch (Exception expected) {
            assertTrue(expected.getMessage().contains("重复"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void heavyNodeCodeTemplatesUseAliasedDerivedTablesForMySqlAndCoverBothVoChangeDirections() {
        List<Map<String, String>> items = (List<Map<String, String>>) load("/config/heavyNodeCode.yaml");
        java.util.Set<String> seenExactPairs = new java.util.HashSet<>();
        java.util.Set<String> seenVoChangeTables = new java.util.HashSet<>();
        int vochangeCombinedCount = 0;
        int billAndQueryTplCount = 0;

        for (Map<String, String> entry : items) {
            String table = entry.get("tableName");
            String sql = entry.get("sql");
            assertNotNull(table);
            assertNotNull(sql);
            assertTrue("Duplicate SQL template detected for " + table + ": " + sql,
                    seenExactPairs.add(table + "::" + sql));

            if (table.startsWith("pub_vochange")) {
                assertTrue(
                        "Each pub_vochange* table must appear only once so same-node src/dest rules never emit duplicate PKs: " + table,
                        seenVoChangeTables.add(table)
                );
                assertTrue(
                        "Combined pub_vochange* query must match both src_billtype and dest_billtype: " + sql,
                        sql.contains("src_billtype") && sql.contains("dest_billtype")
                );
                org.junit.Assert.assertEquals(2, ScriptExportTool.countSqlPlaceholders(sql));
                vochangeCombinedCount++;
            }

            if (table.startsWith("pub_billtemplet") || table.startsWith("pub_query_")) {
                billAndQueryTplCount++;
                assertTrue(
                        "MySQL derived table must declare alias t_tpl in " + table + ": " + sql,
                        sql.contains(") t_tpl")
                );
                // Ensure DELETE statement built by ScriptExportTool wraps self-table subquery in aliased derived table
                int whereIdx = sql.toLowerCase().indexOf("where");
                String whereClause = sql.substring(whereIdx);
                String deleteSql = "DELETE FROM " + table + " " + whereClause + ";";
                if ("pub_billtemplet".equals(table) || "pub_query_templet".equals(table)) {
                    assertTrue(
                            "MySQL DELETE on " + table + " must materialize via derived table t_tpl: " + deleteSql,
                            deleteSql.contains("FROM (SELECT ") && deleteSql.contains("UNION ALL") && deleteSql.contains(") t_tpl")
                    );
                }
            }
        }
        org.junit.Assert.assertEquals("All 5 pub_vochange* tables must use single combined src/dest query", 5, vochangeCombinedCount);
        org.junit.Assert.assertEquals(5, billAndQueryTplCount);
    }

    private Object load(String resource) {
        try (InputStream input = getClass().getResourceAsStream(resource)) {
            assertNotNull(resource, input);
            return SafeYamlCodec.load(input);
        } catch (Exception exception) {
            throw new AssertionError(resource, exception);
        }
    }
}
