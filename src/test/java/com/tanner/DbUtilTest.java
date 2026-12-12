package com.tanner;

import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.progress.ProgressIndicator;
import com.tanner.base.BusinessException;
import com.tanner.base.DbUtil;
import com.tanner.datadictionary.engine.MySqlEngine;
import com.tanner.datadictionary.engine.OracleEngine;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Types;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.rowset.serial.SerialBlob;
import javax.sql.rowset.serial.SerialClob;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class DbUtilTest {

    @Test
    public void selectsDatabaseEngineCaseInsensitively() throws Exception {
        assertTrue(DbUtil.getEngine(connectionFor("MySQL")) instanceof MySqlEngine);
        assertTrue(DbUtil.getEngine(connectionFor("OceanBase")) instanceof MySqlEngine);
        assertTrue(DbUtil.getEngine(connectionFor("Oracle")) instanceof OracleEngine);
    }

    @Test
    public void rejectsUnsupportedDatabase() throws Exception {
        try {
            DbUtil.getEngine(connectionFor("PostgreSQL"));
            fail("Unsupported database should fail");
        } catch (BusinessException expected) {
            assertTrue(expected.getMessage().contains("PostgreSQL"));
        }
    }

    @Test
    public void formatsSqlLiteralsSafely() {
        assertEquals("NULL", DbUtil.getColumnValue(Types.VARCHAR, null));
        assertEquals("'O''Reilly'", DbUtil.getColumnValue(Types.VARCHAR, "O'Reilly"));
        assertEquals("'2026-07-30'", DbUtil.getColumnValue(Types.DATE, "2026-07-30"));
        assertEquals("1", DbUtil.getColumnValue(Types.BOOLEAN, true));
        assertEquals("X'012a'", DbUtil.getColumnValue(Types.VARBINARY,
                new byte[]{0x01, 0x2a}));
        assertEquals("42", DbUtil.getColumnValue(Types.INTEGER, 42));

        // MySQL / OceanBase sql_mode-independent expression emits zero backslashes so replay is identical
        // regardless of whether target session has NO_BACKSLASH_ESCAPES enabled or disabled!
        assertEquals("'O''Reilly'", DbUtil.getColumnValue(Types.VARCHAR, "O'Reilly", true));
        assertEquals(
                "CONCAT('C:',CHAR(92 USING ascii),'nchome',CHAR(92 USING ascii))",
                DbUtil.getColumnValue(Types.VARCHAR, "C:\\nchome\\", true)
        );
        assertEquals(
                "CONCAT('line1',CHAR(10 USING ascii),'line2',CHAR(13 USING ascii),'''end',CHAR(92 USING ascii))",
                DbUtil.getColumnValue(Types.VARCHAR, "line1\nline2\r'end\\", true)
        );
        assertEquals(
                "CONCAT('a',CHAR(0 USING ascii),'b',CHAR(26 USING ascii),'c')",
                DbUtil.getColumnValue(Types.VARCHAR, "a\0b\u001ac", true)
        );
        org.junit.Assert.assertFalse(
                "Mode-independent MySQL expression must contain zero literal backslashes",
                DbUtil.getColumnValue(Types.VARCHAR, "C:\\nchome\\", true).contains("\\")
        );
        // Oracle / standard SQL mode leaves backslashes literal
        assertEquals("'C:\\nchome\\'", DbUtil.getColumnValue(Types.VARCHAR, "C:\\nchome\\", false));
        assertTrue(DbUtil.isMySqlFamilyConnection(connectionFor("MySQL")));
        assertTrue(DbUtil.isMySqlFamilyConnection(connectionFor("OceanBase")));
        org.junit.Assert.assertFalse(DbUtil.isMySqlFamilyConnection(connectionFor("Oracle")));
    }

    @Test
    public void formatsMultiBitByteArrayProperlyAndRejectsUnsupportedBitTypes() {
        // MySQL / OceanBase multi-bit byte[] emits bit literal b'...' instead of "[B@..."
        assertEquals("b'101'", DbUtil.getColumnValue(Types.BIT, new byte[]{5}, true));
        assertEquals("b'0'", DbUtil.getColumnValue(Types.BIT, new byte[]{0}, true));
        assertEquals("b'100000101'", DbUtil.getColumnValue(Types.BIT, new byte[]{1, 5}, true));
        assertEquals("b'0'", DbUtil.getColumnValue(Types.BIT, new byte[0], true));

        // Standard / Oracle dialect emits unsigned integer literal
        assertEquals("5", DbUtil.getColumnValue(Types.BIT, new byte[]{5}, false));
        assertEquals("0", DbUtil.getColumnValue(Types.BIT, new byte[]{0}, false));
        assertEquals("1", DbUtil.getColumnValue(Types.BIT, true, true));
        assertEquals("0", DbUtil.getColumnValue(Types.BIT, false, true));

        // Unsupported return object type aborts script generation cleanly
        try {
            DbUtil.getColumnValue(Types.BIT, new Object(), true);
            fail("Expected IllegalArgumentException for unsupported BIT object type");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("不支持的 BIT/BOOLEAN 字段类型"));
        }
    }

    @Test
    public void readsLobContentsInsteadOfJdbcObjectNames() throws Exception {
        assertEquals("'大字段''内容'", DbUtil.getColumnValue(Types.CLOB,
                new SerialClob("大字段'内容".toCharArray())));
        assertEquals("X'012a'", DbUtil.getColumnValue(Types.BLOB,
                new SerialBlob(new byte[]{0x01, 0x2a})));
    }

    @Test
    public void appliesQueryTimeoutAndPreservesSqlCause() {
        AtomicInteger timeout = new AtomicInteger();
        SQLException sqlFailure = new SQLException("database unavailable");
        PreparedStatement statement = (PreparedStatement) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{PreparedStatement.class},
                (proxy, method, args) -> {
                    if ("setQueryTimeout".equals(method.getName())) {
                        timeout.set((Integer) args[0]);
                        return null;
                    }
                    if ("executeQuery".equals(method.getName())) {
                        throw sqlFailure;
                    }
                    return defaultValue(method.getReturnType());
                });
        Connection connection = (Connection) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{Connection.class},
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        return statement;
                    }
                    return defaultValue(method.getReturnType());
                });

        try {
            DbUtil.executeQuery(connection, "select 1", List.of());
            fail("SQL failure should be propagated");
        } catch (BusinessException expected) {
            assertEquals(DbUtil.QUERY_TIMEOUT_SECONDS, timeout.get());
            assertEquals(sqlFailure, expected.getCause());
        }
    }

    @Test(expected = ProcessCanceledException.class)
    public void rejectsCanceledQueryBeforePreparingStatement() throws Exception {
        ProgressIndicator indicator = (ProgressIndicator) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{ProgressIndicator.class},
                (proxy, method, args) -> {
                    if ("checkCanceled".equals(method.getName())) {
                        throw new ProcessCanceledException();
                    }
                    return defaultValue(method.getReturnType());
                });
        DbUtil.executeQuery(connectionFor("MySQL"), "select 1", List.of(), indicator);
    }

    private Connection connectionFor(String productName) {
        DatabaseMetaData metadata = (DatabaseMetaData) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{DatabaseMetaData.class},
                (proxy, method, args) -> {
                    if ("getDatabaseProductName".equals(method.getName())) {
                        return productName;
                    }
                    return defaultValue(method.getReturnType());
                });
        return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{Connection.class}, (proxy, method, args) -> {
                    if ("getMetaData".equals(method.getName())) {
                        return metadata;
                    }
                    return defaultValue(method.getReturnType());
                });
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
