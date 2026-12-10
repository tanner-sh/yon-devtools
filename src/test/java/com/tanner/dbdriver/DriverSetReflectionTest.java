package com.tanner.dbdriver;

import com.tanner.dbdriver.entity.DatabaseDriverInfo;
import com.tanner.dbdriver.entity.DatabaseDriverSetInfo;
import com.tanner.dbdriver.entity.DriverInfo;
import com.tanner.prop.xml.PropXml;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/**
 * Regression guard: dbdriver entities are Kotlin classes filled by the Java field-reflection
 * deserializer (XMLToObject). Field names, mutability and boxed Integer types must stay compatible.
 */
public class DriverSetReflectionTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void parsesDbDriverSetIntoKotlinEntities() throws Exception {
        File home = temporaryFolder.newFolder();
        File bin = new File(home, "ierp/bin");
        assertEquals(true, bin.mkdirs());
        Files.writeString(new File(bin, "dbdriverset.xml").toPath(), """
                <?xml version="1.0" encoding="UTF-8"?>
                <DatabaseDriverSet>
                  <database>
                    <databaseType>ORACLE11G</databaseType>
                    <driver>
                      <driverType>ORACLE11G</driverType>
                      <driverLib>ojdbc6.jar</driverLib>
                      <driverClass>oracle.jdbc.OracleDriver</driverClass>
                      <driverUrl>jdbc:oracle:thin:@{hostname}:{port}:{dbname}</driverUrl>
                      <maxCon>50</maxCon>
                      <minCon>1</minCon>
                    </driver>
                  </database>
                  <database>
                    <databaseType>SQLSERVER2008</databaseType>
                    <driver>
                      <driverType>SQLSERVER2008</driverType>
                      <driverClass>com.microsoft.sqlserver.jdbc.SQLServerDriver</driverClass>
                      <driverUrl>jdbc:sqlserver://{hostname}:{port};database={dbname}</driverUrl>
                    </driver>
                    <driver>
                      <driverType>SQLSERVER2008-JTDS</driverType>
                      <driverClass>net.sourceforge.jtds.jdbc.Driver</driverClass>
                      <driverUrl>jdbc:jtds:sqlserver://{hostname}:{port}/{dbname}</driverUrl>
                      <maxCon>null</maxCon>
                    </driver>
                  </database>
                </DatabaseDriverSet>
                """);

        DatabaseDriverSetInfo set = new PropXml().getDriverSet(home.getPath());

        DatabaseDriverInfo[] databases = set.getDatabase();
        assertNotNull(databases);
        assertEquals(2, databases.length);

        DatabaseDriverInfo oracle = databases[0];
        assertEquals("ORACLE11G", oracle.getDatabaseType());
        assertEquals("ORACLE11G", oracle.toString());
        DriverInfo oracleDriver = oracle.getDatabase()[0];
        assertEquals("ORACLE11G", oracleDriver.getDriverType());
        assertEquals("ojdbc6.jar", oracleDriver.getDriverLib());
        assertEquals("oracle.jdbc.OracleDriver", oracleDriver.getDriverClass());
        assertEquals("jdbc:oracle:thin:@{hostname}:{port}:{dbname}", oracleDriver.getDriverUrl());
        assertEquals(Integer.valueOf(50), oracleDriver.getMaxCon());
        assertEquals(Integer.valueOf(1), oracleDriver.getMinCon());

        DriverInfo[] sqlServerDrivers = databases[1].getDatabase();
        assertEquals(2, sqlServerDrivers.length);
        assertEquals("SQLSERVER2008-JTDS", sqlServerDrivers[1].getDriverType());
        assertNull(sqlServerDrivers[0].getDriverLib());
        assertNull(sqlServerDrivers[1].getMaxCon());
    }
}
