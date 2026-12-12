package com.tanner.datadictionary.engine;

import com.tanner.datadictionary.entity.ColumnInfo;
import com.tanner.datadictionary.entity.TableInfo;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;

public class MySqlEngineTest {

    @Test
    public void loadsAllColumnEnumsWithOneMetadataQuery() throws Exception {
        AtomicInteger enumQueries = new AtomicInteger();

        Connection connection = connectionReturning(sql -> {
            if (sql.contains("INFORMATION_SCHEMA.COLUMNS")) {
                return List.of(
                        row("COLUMN_NAME", "STATUS", "COLUMN_ID", 1,
                                "DATA_TYPE", "tinyint", "NULLABLE", "YES",
                                "DATA_DEFAULT", null, "COMMENTS", "状态"),
                        row("COLUMN_NAME", "TYPE", "COLUMN_ID", 2,
                                "DATA_TYPE", "varchar(20)", "NULLABLE", "YES",
                                "DATA_DEFAULT", null, "COMMENTS", "类型"));
            }
            if (sql.contains("JOIN MD_ENUMVALUE")) {
                enumQueries.incrementAndGet();
                return List.of(
                        row("PROPERTY_NAME", "STATUS", "ENUM_VALUE", "0", "ENUM_NAME", "停用"),
                        row("PROPERTY_NAME", "STATUS", "ENUM_VALUE", "1", "ENUM_NAME", "启用"),
                        row("PROPERTY_NAME", "TYPE", "ENUM_VALUE", "A", "ENUM_NAME", "甲"));
            }
            throw new AssertionError("Unexpected query: " + sql);
        });
        List<ColumnInfo> columns = new MySqlEngine().getAllColumnInfo(connection, "DEMO", false);

        assertEquals(2, columns.size());
        assertEquals("0=停用;\n1=启用;", columns.get(0).getEnumValue());
        assertEquals("A=甲;", columns.get(1).getEnumValue());
        assertEquals(1, enumQueries.get());
    }

    @Test
    public void loadsTableCommentsInBatchesAndKeepsNativeFallback() throws Exception {
        AtomicInteger metadataQueries = new AtomicInteger();
        List<Map<String, Object>> nativeRows = new ArrayList<>();
        for (int i = 0; i < 901; i++) {
            nativeRows.add(row("TABLE_NAME", "table_" + i, "TABLE_COMMENT", "Database comment " + i));
        }
        Connection connection = connectionReturning(sql -> {
            if (sql.contains("INFORMATION_SCHEMA.TABLES")) {
                return nativeRows;
            }
            int batch = metadataQueries.incrementAndGet();
            assertEquals(batch == 1 ? 900L : 1L, sql.chars().filter(c -> c == '?').count());
            return batch == 1
                    ? List.of(row("TABLE_NAME", "TABLE_0", "DISPLAYNAME", "NC comment"))
                    : List.of();
        });
        List<TableInfo> tables = new MySqlEngine().getAllTableInfo(connection, "demo", null);
        assertEquals(901, tables.size());
        assertEquals(2, metadataQueries.get());
        assertEquals("NC comment", tables.get(0).getComment());
        assertEquals("Database comment 900", tables.get(900).getComment());

        Connection plainSchema = connectionReturning(sql -> {
            if (sql.contains("INFORMATION_SCHEMA.TABLES")) {
                return nativeRows;
            }
            throw new SQLException("MD_CLASS does not exist");
        });
        assertEquals("Database comment 0",
                new MySqlEngine().getAllTableInfo(plainSchema, "demo", null).getFirst().getComment());
    }

    @Test
    public void fiveHundredTablesUseBoundedBatchesOnBothEngines() throws Exception {
        var tables = new ArrayList<TableInfo>();
        for (int i = 0; i < 500; i++) tables.add(new TableInfo("TAB_" + i, ""));
        for (String product : List.of("Oracle", "MySQL")) {
            var queries = new AtomicInteger();
            Connection connection = connectionReturning(product, sql -> {
                queries.incrementAndGet();
                assertEquals(sql.contains("INFORMATION_SCHEMA") ? 101L : 100L,
                        sql.chars().filter(c -> c == '?').count());
                return List.of();
            });
            var tool = new com.tanner.datadictionary.tool.DataDictionaryExportTool(
                    connection, new com.intellij.openapi.progress.EmptyProgressIndicator());
            var result = tool.load(tables, false);
            assertEquals(500, result.size());
            assertEquals("TAB_499", result.get(499).getTableInfo().getTableName());
            assertEquals(product.equals("Oracle") ? 20 : 10, queries.get());
        }
    }

    @Test
    public void sameColumnNamesKeepPerTableCommentsAndEnums() throws Exception {
        for (IEngine engine : List.of(new OracleEngine(), new MySqlEngine())) {
            Connection connection = connectionReturning(sql -> {
                if (sql.contains("JOIN MD_ENUMVALUE")) return List.of(
                        row("TABLE_NAME", "B", "PROPERTY_NAME", "FLAG", "ENUM_NAME", "停用", "ENUM_VALUE", "0"),
                        row("TABLE_NAME", "A", "PROPERTY_NAME", "FLAG", "ENUM_NAME", "启用", "ENUM_VALUE", "1"));
                if (sql.contains("MD_COLUMN")) return List.of(
                        row("TABLE_NAME", "A", "NAME", "flag", "DISPLAYNAME", "NC"));
                if (sql.contains("USER_COL_COMMENTS")) return List.of(
                        row("TABLE_NAME", "B", "COLUMN_NAME", "FLAG", "COMMENTS", "B"));
                return List.of(row("TABLE_NAME", "B", "COLUMN_NAME", "FLAG", "COLUMN_ID", 2, "COMMENTS", "B"),
                        row("TABLE_NAME", "A", "COLUMN_NAME", "FLAG", "COLUMN_ID", 1, "COMMENTS", "A"),
                        row("TABLE_NAME", "A", "COLUMN_NAME", "DEF12", "COLUMN_ID", 2, "COMMENTS", null));
            });
            var result = engine.loadColumnBatch(connection, List.of("A", "B"), true, null);
            assertEquals(1, result.get("A").size());
            assertEquals(engine instanceof OracleEngine ? "NC" : "A", result.get("A").get(0).getComment());
            assertEquals("B", result.get("B").get(0).getComment());
            assertEquals("1=启用;", result.get("A").get(0).getEnumValue());
            assertEquals("0=停用;", result.get("B").get(0).getEnumValue());
        }
    }

    @FunctionalInterface
    private interface Query {
        List<Map<String, Object>> rows(String sql) throws SQLException;
    }

    private Connection connectionReturning(Query query) {
        return connectionReturning("MySQL", query);
    }

    private Connection connectionReturning(String product, Query query) {
        return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{Connection.class}, (proxy, method, args) -> {
                    if ("getMetaData".equals(method.getName())) {
                        return Proxy.newProxyInstance(getClass().getClassLoader(),
                                new Class[]{java.sql.DatabaseMetaData.class}, (p, m, a) ->
                                        "getDatabaseProductName".equals(m.getName()) ? product : defaultValue(m.getReturnType()));
                    }
                    if ("getCatalog".equals(method.getName())) {
                        return "demo";
                    }
                    if ("prepareStatement".equals(method.getName())) {
                        String sql = ((String) args[0]).toUpperCase(Locale.ROOT);
                        return Proxy.newProxyInstance(getClass().getClassLoader(),
                                new Class[]{PreparedStatement.class}, (statement, call, parameters) ->
                                        "executeQuery".equals(call.getName())
                                                ? resultSet(query.rows(sql))
                                                : defaultValue(call.getReturnType()));
                    }
                    return defaultValue(method.getReturnType());
                });
    }

    private ResultSet resultSet(List<Map<String, Object>> rows) {
        List<String> columns = rows.isEmpty() ? List.of()
                : List.copyOf(rows.get(0).keySet());
        ResultSetMetaData metadata = (ResultSetMetaData) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{ResultSetMetaData.class},
                (proxy, method, args) -> {
                    if ("getColumnCount".equals(method.getName())) {
                        return columns.size();
                    }
                    if ("getColumnLabel".equals(method.getName())) {
                        return columns.get((Integer) args[0] - 1);
                    }
                    return defaultValue(method.getReturnType());
                });
        int[] index = {-1};
        return (ResultSet) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{ResultSet.class}, (proxy, method, args) -> {
                    if ("next".equals(method.getName())) {
                        return ++index[0] < rows.size();
                    }
                    if ("getMetaData".equals(method.getName())) {
                        return metadata;
                    }
                    if ("getObject".equals(method.getName())) {
                        return rows.get(index[0]).get(columns.get((Integer) args[0] - 1));
                    }
                    return defaultValue(method.getReturnType());
                });
    }

    private Map<String, Object> row(Object... values) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < values.length; i += 2) {
            row.put((String) values[i], values[i + 1]);
        }
        return row;
    }

    private Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == char.class) {
            return '\0';
        }
        return 0;
    }
}
