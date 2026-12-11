package com.tanner;

import com.tanner.base.XmlUtil;
import com.tanner.prop.entity.DataSourceMeta;
import com.tanner.prop.entity.PropInfo;
import com.tanner.prop.xml.PropXml;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.Charset;
import java.nio.file.Files;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class PropXmlSafetyTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void missingDesignSynthesizesInMemoryCloneWithoutTouchingDisk() throws Exception {
        File home = temporaryFolder.newFolder("home");
        File propFile = new File(home, "ierp/bin/prop.xml");
        Files.createDirectories(propFile.getParentFile().toPath());
        String xml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <root>
                  <isEncode>false</isEncode>
                  <dataSource>
                    <dataSourceName>business</dataSourceName>
                    <databaseType>ORACLE11G</databaseType>
                    <databaseUrl>jdbc:oracle:thin:@127.0.0.1:1521:orcl</databaseUrl>
                    <user>nc65</user>
                    <password>secret</password>
                    <isBase>true</isBase>
                  </dataSource>
                </root>
                """;
        byte[] originalBytes = xml.getBytes(Charset.forName("UTF-8"));
        Files.write(propFile.toPath(), originalBytes);

        PropXml propXml = new PropXml();
        DataSourceMeta[] loaded = propXml.getDSMetaWithDesign(propFile.getPath(), home.getPath());

        assertEquals(2, loaded.length);
        assertEquals("design", loaded[0].getDataSourceName());
        assertFalse(loaded[0].isBase());
        assertEquals("secret", loaded[0].getPassword());
        assertEquals("business", loaded[1].getDataSourceName());
        assertTrue(loaded[1].isBase());
        assertArrayEquals(originalBytes, Files.readAllBytes(propFile.toPath()));
    }

    @Test
    public void parsesModernBipV81TagsAndGb2312EncodingCleanly() throws Exception {
        File home = temporaryFolder.newFolder("bip81-home");
        File propFile = new File(home, "ierp/bin/prop.xml");
        Files.createDirectories(propFile.getParentFile().toPath());
        String xml = """
                <?xml version="1.0" encoding='gb2312'?>
                <root>
                  <enableHotDeploy>false</enableHotDeploy>
                  <domain>
                    <server>
                      <name>server</name>
                      <http>
                        <address>127.0.0.1</address>
                        <port>8088</port>
                      </http>
                    </server>
                  </domain>
                  <isEncode>true</isEncode>
                  <dataSource>
                    <dataSourceName>design</dataSourceName>
                    <oidMark>AA</oidMark>
                    <databaseUrl>jdbc:oracle:thin:@127.0.0.1:1521/pdb</databaseUrl>
                    <user>bip_dev</user>
                    <password>falppamjnpmihich</password>
                    <driverClassName>oracle.jdbc.OracleDriver</driverClassName>
                    <databaseType>ORACLE19C</databaseType>
                    <maxCon>50</maxCon>
                    <minCon>5</minCon>
                    <dualFlag>false</dualFlag>
                    <checkConn>false</checkConn>
                    <desAllConn>false</desAllConn>
                    <checkTime>300</checkTime>
                    <preSql></preSql>
                    <preStateNum>5</preStateNum>
                  </dataSource>
                  <isTraditionalDeploy>true</isTraditionalDeploy>
                  <securityDataSource>design</securityDataSource>
                  <filesConfigDataSource>design</filesConfigDataSource>
                </root>
                """;
        Files.write(propFile.toPath(), xml.getBytes(Charset.forName("GB2312")));

        PropInfo info = new PropXml().loadPropInfo(propFile);
        assertNotNull(info.getDomain());
        assertNotNull(info.getDomain().getServer());
        assertEquals(Integer.valueOf(8088), info.getDomain().getServer().getHttp()[0].getPort());

        DataSourceMeta[] metas = info.getDataSource(home.getPath());
        assertEquals(1, metas.length);
        assertEquals("design", metas[0].getDataSourceName());
        assertEquals("ORACLE19C", metas[0].getDatabaseType());
        assertEquals("sa", metas[0].getPassword());
        assertTrue(metas[0].isPasswordDecoded());
    }

    @Test
    public void recoversFromDuplicateXmlDeclarationAndTrailingJunkWhileStillRejectingDoctype() throws Exception {
        File malicious = temporaryFolder.newFile("xxe.xml");
        Files.writeString(malicious.toPath(), """
                <?xml version="1.0"?>
                <!DOCTYPE root [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
                <root>&xxe;</root>
                """);
        try {
            XmlUtil.parse(malicious);
            fail("DOCTYPE must be rejected");
        } catch (Exception expected) {
            assertNotNull(expected.getMessage());
        }
        try {
            new PropXml().loadPropInfo(malicious);
            fail("PropXml recovery must never bypass DOCTYPE rejection");
        } catch (Exception expected) {
            assertNotNull(expected.getMessage());
        }

        // Real-world damaged prop.xml shape (duplicate prolog + trailing element after </root>)
        File damaged = temporaryFolder.newFile("damaged-prop.xml");
        Files.writeString(damaged.toPath(), """
                <?xml version="1.0" encoding="UTF-8"?>
                <?xml version="1.0" encoding="gb2312"?>
                <root ClassType="com.tanner.prop.entity.PropInfo">
                  <isEncode>false</isEncode>
                  <dataSource>
                    <dataSourceName>design</dataSourceName>
                    <user>recovered_user</user>
                    <password>plain_pwd</password>
                  </dataSource>
                </root>
                <dataSource>
                  <dataSourceName>dangling</dataSourceName>
                </dataSource>
                """);

        DataSourceMeta[] recovered = new PropXml().getDSMetaWithDesign(damaged.getPath(), temporaryFolder.getRoot().getPath());
        assertEquals(1, recovered.length);
        assertEquals("recovered_user", recovered[0].getUser());
        assertEquals("plain_pwd", recovered[0].getPassword());
    }

    @Test
    public void undecodablePasswordDoesNotAbortPropXmlLoading() throws Exception {
        File home = temporaryFolder.newFolder("custom-sec-home");
        byte[] content = """
                <?xml version="1.0" encoding="UTF-8"?>
                <root>
                  <isEncode>true</isEncode>
                  <dataSource>
                    <dataSourceName>design</dataSourceName>
                    <databaseType>MYSQL</databaseType>
                    <user>root</user>
                    <password>UNKNOWN_CUSTOM_CIPHER_PAYLOAD</password>
                  </dataSource>
                </root>
                """.getBytes(Charset.forName("UTF-8"));

        DataSourceMeta[] metas = new PropXml().getDSMetaWithDesign(content, home.getPath());
        assertEquals(1, metas.length);
        assertEquals("design", metas[0].getDataSourceName());
        assertEquals("root", metas[0].getUser());
        assertEquals("", metas[0].getPassword());
        assertFalse(metas[0].isPasswordDecoded());
    }
}
