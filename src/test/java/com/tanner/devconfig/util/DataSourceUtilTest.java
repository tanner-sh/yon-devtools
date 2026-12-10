package com.tanner.devconfig.util;

import com.tanner.base.BusinessException;
import com.tanner.dbdriver.entity.DriverInfo;
import com.tanner.prop.entity.DataSourceMeta;
import org.junit.Test;

import javax.swing.JComboBox;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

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

    private DriverInfo driver(String driverClass, String url) {
        DriverInfo driver = new DriverInfo();
        driver.setDriverClass(driverClass);
        driver.setDriverUrl(url);
        return driver;
    }

    @Test
    public void collectingDatasourcesPreservesPoolSettings() throws Exception {
        DataSourceMeta meta = new DataSourceMeta();
        meta.setDataSourceName("business");
        meta.setMaxCon(17);
        meta.setMinCon(4);
        JComboBox<String> comboBox = new JComboBox<>(new String[]{"business"});

        DataSourceMeta[] collected = DataSourceUtil.collectDataSourcesForSave(
                comboBox, Map.of("business", meta));

        assertEquals(17, collected[0].getMaxCon());
        assertEquals(4, collected[0].getMinCon());
    }

    @Test
    public void collectingDatasourcesRejectsOutOfSyncUiState() throws Exception {
        JComboBox<String> comboBox = new JComboBox<>(new String[]{"missing"});
        try {
            DataSourceUtil.collectDataSourcesForSave(comboBox, Map.of());
            fail("Missing datasource should fail");
        } catch (BusinessException expected) {
            assertEquals("数据源列表与配置不一致: missing", expected.getMessage());
        }
    }
}
