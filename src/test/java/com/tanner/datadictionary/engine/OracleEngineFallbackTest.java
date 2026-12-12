package com.tanner.datadictionary.engine;

import com.tanner.datadictionary.entity.ColumnInfo;
import com.tanner.datadictionary.entity.TableInfo;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;

public class OracleEngineFallbackTest {

    @Test
    public void fallsBackToOracleCommentsWhenMetadataTablesAreUnavailable() throws Exception {
        OracleEngine engine = new OracleEngine();
        Connection connection = connectionWithoutMetadataTables();

        List<TableInfo> tables = engine.getAllTableInfo(connection, "DEMO", null);
        assertEquals(1, tables.size());
        assertEquals("标准表备注", tables.get(0).getComment());

        List<ColumnInfo> columns = engine.getAllColumnInfo(connection, "DEMO", false);
        assertEquals(1, columns.size());
        assertEquals("标准字段备注", columns.get(0).getComment());
        assertEquals("", columns.get(0).getEnumValue());
    }

    @Test
    public void loadsAllColumnEnumsWithOneMetadataQuery() throws Exception {
        AtomicInteger enumQueries = new AtomicInteger();
        OracleEngine engine = new OracleEngine();

        List<ColumnInfo> columns = engine.getAllColumnInfo(
                connectionWithMetadataEnums(enumQueries), "DEMO", false);

        assertEquals(2, columns.size());
        assertEquals("0=停用;\n1=启用;", columns.get(0).getEnumValue());
        assertEquals("A=甲;", columns.get(1).getEnumValue());
        assertEquals(1, enumQueries.get());
    }

    @Test
    public void loadsTableMetadataCommentsWithOneQueryPerBatch() throws Exception {
        AtomicInteger metadataQueries = new AtomicInteger();
        OracleEngine engine = new OracleEngine();

        List<TableInfo> tables = engine.getAllTableInfo(
                connectionWithTableMetadata(metadataQueries), "DEMO", null);

        assertEquals(3, tables.size());
        assertEquals("元数据备注一", tables.get(0).getComment());
        assertEquals("元数据备注二", tables.get(1).getComment());
        assertEquals("标准备注三", tables.get(2).getComment());
        assertEquals(1, metadataQueries.get());
    }

    @Test
    public void fallsBackPerColumnToOracleCommentsWhenOnlySomeColumnsExistInMdColumn() throws Exception {
        OracleEngine engine = new OracleEngine();
        Connection conn = (Connection) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class[]{Connection.class},
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        String sql = ((String) args[0]).toUpperCase();
                        return (PreparedStatement) Proxy.newProxyInstance(
                                getClass().getClassLoader(),
                                new Class[]{PreparedStatement.class},
                                (ps, psMethod, psArgs) -> {
                                    if ("executeQuery".equals(psMethod.getName())) {
                                        if (sql.contains("USER_TAB_COLUMNS")) {
                                            org.junit.Assert.assertTrue(sql.contains("ORDER BY COLUMN_ID"));
                                            return resultSet(List.of(
                                                    row("COLUMN_NAME", "PK_BILL",
                                                            "COLUMN_ID", BigDecimal.ONE,
                                                            "DATA_TYPE", "CHAR",
                                                            "NULLABLE", "N",
                                                            "DATA_DEFAULT", null),
                                                    row("COLUMN_NAME", "EXT_REMARK",
                                                            "COLUMN_ID", BigDecimal.TWO,
                                                            "DATA_TYPE", "VARCHAR2",
                                                            "NULLABLE", "Y",
                                                            "DATA_DEFAULT", null)));
                                        }
                                        if (sql.contains("MD_COLUMN")) {
                                            // Only PK_BILL is registered in MD_COLUMN; EXT_REMARK is a DB-only custom column
                                            return resultSet(List.of(
                                                    row("NAME", "pk_bill", "DISPLAYNAME", "单据主键")));
                                        }
                                        if (sql.contains("USER_COL_COMMENTS")) {
                                            return resultSet(List.of(
                                                    row("COLUMN_NAME", "PK_BILL", "COMMENTS", "数据库主键旧注释"),
                                                    row("COLUMN_NAME", "EXT_REMARK", "COMMENTS", "二开扩展备注")));
                                        }
                                        return resultSet(List.of());
                                    }
                                    return defaultValue(psMethod.getReturnType());
                                });
                    }
                    return defaultValue(method.getReturnType());
                });

        List<ColumnInfo> cols = engine.getAllColumnInfo(conn, "AR_APBILL", false);
        assertEquals(2, cols.size());
        assertEquals("单据主键", cols.get(0).getComment());
        assertEquals("二开扩展备注", cols.get(1).getComment());
    }

    @Test
    public void formatsOracleColumnLengthPrecisionScaleAndCharSemantics() throws Exception {
        assertEquals("VARCHAR2(100 CHAR)", OracleEngine.formatOracleColumnType("VARCHAR2", 400, null, null, 100, "C"));
        assertEquals("VARCHAR2(50)", OracleEngine.formatOracleColumnType("VARCHAR2", 50, null, null, 50, "B"));
        assertEquals("CHAR(20)", OracleEngine.formatOracleColumnType("CHAR", 20, null, null, 20, "B"));
        assertEquals("NVARCHAR2(60)", OracleEngine.formatOracleColumnType("NVARCHAR2", 120, null, null, 60, "C"));
        assertEquals("NUMBER(18,2)", OracleEngine.formatOracleColumnType("NUMBER", 22, 18, 2, 0, null));
        assertEquals("NUMBER(10)", OracleEngine.formatOracleColumnType("NUMBER", 22, 10, 0, 0, null));
        assertEquals("NUMBER(*,0)", OracleEngine.formatOracleColumnType("NUMBER", 22, null, 0, 0, null));
        assertEquals("NUMBER", OracleEngine.formatOracleColumnType("NUMBER", 22, null, null, 0, null));
        assertEquals("RAW(16)", OracleEngine.formatOracleColumnType("RAW", 16, null, null, 0, null));
        assertEquals("FLOAT(63)", OracleEngine.formatOracleColumnType("FLOAT", 22, 63, null, 0, null));
        assertEquals("TIMESTAMP(6)", OracleEngine.formatOracleColumnType("TIMESTAMP(6)", 11, null, 6, 0, null));
        assertEquals("DATE", OracleEngine.formatOracleColumnType("DATE", 7, null, null, 0, null));

        OracleEngine engine = new OracleEngine();
        Connection conn = (Connection) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class[]{Connection.class},
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        String sql = ((String) args[0]).toUpperCase();
                        return (PreparedStatement) Proxy.newProxyInstance(
                                getClass().getClassLoader(),
                                new Class[]{PreparedStatement.class},
                                (ps, psMethod, psArgs) -> {
                                    if ("executeQuery".equals(psMethod.getName())) {
                                        if (sql.contains("USER_TAB_COLUMNS")) {
                                            return resultSet(List.of(
                                                    row("COLUMN_NAME", "AMOUNT",
                                                            "COLUMN_ID", BigDecimal.ONE,
                                                            "DATA_TYPE", "NUMBER",
                                                            "DATA_LENGTH", BigDecimal.valueOf(22),
                                                            "DATA_PRECISION", BigDecimal.valueOf(28),
                                                            "DATA_SCALE", BigDecimal.valueOf(8),
                                                            "CHAR_LENGTH", BigDecimal.ZERO,
                                                            "CHAR_USED", null,
                                                            "NULLABLE", "Y",
                                                            "DATA_DEFAULT", null),
                                                    row("COLUMN_NAME", "TITLE",
                                                            "COLUMN_ID", BigDecimal.TWO,
                                                            "DATA_TYPE", "VARCHAR2",
                                                            "DATA_LENGTH", BigDecimal.valueOf(400),
                                                            "DATA_PRECISION", null,
                                                            "DATA_SCALE", null,
                                                            "CHAR_LENGTH", BigDecimal.valueOf(100),
                                                            "CHAR_USED", "C",
                                                            "NULLABLE", "N",
                                                            "DATA_DEFAULT", null)));
                                        }
                                        return resultSet(List.of());
                                    }
                                    return defaultValue(psMethod.getReturnType());
                                });
                    }
                    return defaultValue(method.getReturnType());
                });
        List<ColumnInfo> cols = engine.getAllColumnInfo(conn, "FI_DEMO", false);
        assertEquals("NUMBER(28,8)", cols.get(0).getType());
        assertEquals("VARCHAR2(100 CHAR)", cols.get(1).getType());
    }

    private Connection connectionWithoutMetadataTables() {
        return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{Connection.class}, (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        return preparedStatement((String) args[0]);
                    }
                    return defaultValue(method.getReturnType());
                });
    }

    private Connection connectionWithMetadataEnums(AtomicInteger enumQueries) {
        return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{Connection.class}, (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        String sql = (String) args[0];
                        return (PreparedStatement) Proxy.newProxyInstance(
                                getClass().getClassLoader(),
                                new Class[]{PreparedStatement.class},
                                (statement, statementMethod, statementArgs) -> {
                                    if ("executeQuery".equals(statementMethod.getName())) {
                                        if (sql.toUpperCase().contains("USER_TAB_COLUMNS")) {
                                            return resultSet(List.of(
                                                    row("COLUMN_NAME", "STATUS",
                                                            "COLUMN_ID", BigDecimal.ONE,
                                                            "DATA_TYPE", "NUMBER",
                                                            "NULLABLE", "Y",
                                                            "DATA_DEFAULT", null),
                                                    row("COLUMN_NAME", "TYPE",
                                                            "COLUMN_ID", BigDecimal.TWO,
                                                            "DATA_TYPE", "VARCHAR2",
                                                            "NULLABLE", "Y",
                                                            "DATA_DEFAULT", null)));
                                        }
                                        if (sql.toUpperCase().contains("MD_COLUMN")) {
                                            return resultSet(List.of());
                                        }
                                        if (sql.toUpperCase().contains("USER_COL_COMMENTS")) {
                                            return resultSet(List.of());
                                        }
                                        if (sql.toUpperCase().contains("JOIN MD_ENUMVALUE")) {
                                            enumQueries.incrementAndGet();
                                            return resultSet(List.of(
                                                    row("PROPERTY_NAME", "STATUS",
                                                            "ENUM_VALUE", "0",
                                                            "ENUM_NAME", "停用"),
                                                    row("PROPERTY_NAME", "STATUS",
                                                            "ENUM_VALUE", "1",
                                                            "ENUM_NAME", "启用"),
                                                    row("PROPERTY_NAME", "TYPE",
                                                            "ENUM_VALUE", "A",
                                                            "ENUM_NAME", "甲")));
                                        }
                                        return resultSet(List.of());
                                    }
                                    return defaultValue(statementMethod.getReturnType());
                                });
                    }
                    return defaultValue(method.getReturnType());
                });
    }

    private Connection connectionWithTableMetadata(AtomicInteger metadataQueries) {
        return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{Connection.class}, (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        String sql = (String) args[0];
                        return (PreparedStatement) Proxy.newProxyInstance(
                                getClass().getClassLoader(),
                                new Class[]{PreparedStatement.class},
                                (statement, statementMethod, statementArgs) -> {
                                    if ("executeQuery".equals(statementMethod.getName())) {
                                        if (sql.toUpperCase().contains("USER_TAB_COMMENTS")) {
                                            return resultSet(List.of(
                                                    row("TABLE_NAME", "TABLE_ONE",
                                                            "COMMENTS", "标准备注一"),
                                                    row("TABLE_NAME", "TABLE_TWO",
                                                            "COMMENTS", "标准备注二"),
                                                    row("TABLE_NAME", "TABLE_THREE",
                                                            "COMMENTS", "标准备注三")));
                                        }
                                        if (sql.toUpperCase().contains("MD_CLASS")) {
                                            metadataQueries.incrementAndGet();
                                            return resultSet(List.of(
                                                    row("TABLE_NAME", "TABLE_ONE",
                                                            "DISPLAYNAME", "元数据备注一"),
                                                    row("TABLE_NAME", "TABLE_TWO",
                                                            "DISPLAYNAME", "元数据备注二")));
                                        }
                                        return resultSet(List.of());
                                    }
                                    return defaultValue(statementMethod.getReturnType());
                                });
                    }
                    return defaultValue(method.getReturnType());
                });
    }

    private PreparedStatement preparedStatement(String sql) {
        return (PreparedStatement) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{PreparedStatement.class}, (proxy, method, args) -> {
                    if ("executeQuery".equals(method.getName())) {
                        if (sql.toUpperCase().contains("MD_")) {
                            throw new SQLException("metadata table unavailable");
                        }
                        if (sql.toUpperCase().contains("USER_TAB_COMMENTS")) {
                            return resultSet(List.of(row(
                                    "TABLE_NAME", "DEMO",
                                    "COMMENTS", "标准表备注")));
                        }
                        if (sql.toUpperCase().contains("USER_TAB_COLUMNS")) {
                            return resultSet(List.of(row(
                                    "COLUMN_NAME", "CODE",
                                    "COLUMN_ID", BigDecimal.ONE,
                                    "DATA_TYPE", "VARCHAR2",
                                    "NULLABLE", "Y",
                                    "DATA_DEFAULT", null)));
                        }
                        if (sql.toUpperCase().contains("USER_COL_COMMENTS")) {
                            return resultSet(List.of(row(
                                    "COLUMN_NAME", "CODE",
                                    "COMMENTS", "标准字段备注")));
                        }
                        return resultSet(List.of());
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
