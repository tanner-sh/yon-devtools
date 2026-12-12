package com.tanner.devconfig.util;

import com.tanner.base.BusinessException;
import com.tanner.dbdriver.entity.DriverInfo;
import com.tanner.prop.entity.DataSourceMeta;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class DataSourceUtilTest {

    @Test
    public void connectionUrlPreservesExistingJdbcOptionsEvenWhenHostChanges() throws Exception {
        DataSourceMeta meta = new DataSourceMeta();
        meta.setDriverClassName("test.Driver");
        meta.setDatabaseUrl("jdbc:oceanbase://db:2883/erp?sslMode=VERIFY_IDENTITY");
        DriverInfo driver = driver("test.Driver", "jdbc:oceanbase://localhost:2883/example");

        assertEquals(meta.getDatabaseUrl(),
                DataSourceUtil.resolveConnectionUrl(meta, driver, "db", "2883", "erp"));
        assertEquals("jdbc:oceanbase://replacement:2883/erp?sslMode=VERIFY_IDENTITY",
                DataSourceUtil.resolveConnectionUrl(meta, driver, "replacement", "2883", "erp"));
        assertEquals("jdbc:mysql://replacement:3306/erp",
                DataSourceUtil.resolveConnectionUrl(meta, driver("mysql.Driver",
                        "jdbc:mysql://localhost:3306/example"), "replacement", "3306", "erp"));
    }

    @Test
    public void opaqueOracleAliasIsPreservedAndCannotBeSilentlyEdited() throws Exception {
        DataSourceMeta meta = new DataSourceMeta();
        meta.setDriverClassName("oracle.Driver");
        meta.setDatabaseUrl("jdbc:oracle:thin:@my_alias");
        DriverInfo driver = driver("oracle.Driver", "jdbc:oracle:thin:@localhost:1521:example");
        assertEquals(meta.getDatabaseUrl(), DataSourceUtil.resolveConnectionUrl(meta, driver, "", "", ""));
        org.junit.Assert.assertThrows(BusinessException.class,
                () -> DataSourceUtil.resolveConnectionUrl(meta, driver, "other-host", "", ""));
    }

    @Test
    public void multiAddressOracleDescriptorIsPreservedWhenUnmodifiedAndRejectedOnSingleHostEdit() throws Exception {
        String multiAddrUrl = "jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS_LIST=" +
                "(ADDRESS=(PROTOCOL=TCP)(HOST=10.0.0.1)(PORT=1521))" +
                "(ADDRESS=(PROTOCOL=TCP)(HOST=10.0.0.2)(PORT=1521)))" +
                "(CONNECT_DATA=(SERVICE_NAME=orcl)))";
        DataSourceMeta meta = new DataSourceMeta();
        meta.setDriverClassName("oracle.jdbc.OracleDriver");
        meta.setDatabaseUrl(multiAddrUrl);
        DriverInfo driver = driver("oracle.jdbc.OracleDriver", "jdbc:oracle:thin:@localhost:1521:orcl");

        assertEquals(multiAddrUrl,
                DataSourceUtil.resolveConnectionUrl(meta, driver, "10.0.0.1", "1521", "orcl"));
        org.junit.Assert.assertThrows(BusinessException.class,
                () -> DataSourceUtil.resolveConnectionUrl(meta, driver, "10.0.0.9", "1521", "orcl"));
    }

    private DriverInfo driver(String driverClass, String url) {
        DriverInfo driver = new DriverInfo();
        driver.setDriverClass(driverClass);
        driver.setDriverUrl(url);
        return driver;
    }
}
