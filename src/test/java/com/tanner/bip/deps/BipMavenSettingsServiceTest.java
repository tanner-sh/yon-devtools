package com.tanner.bip.deps;

import org.junit.Assert;
import org.junit.Test;

public class BipMavenSettingsServiceTest {

    @Test
    public void rendersSettingsXmlWithoutCredentialsAndStripsTrailingPath() {
        String xml = BipMavenSettingsService.renderSettingsXml(
                "https://repo.yyrd.com/artifactory/repository/",
                null,
                null
        );
        Assert.assertTrue(xml.contains("<url>https://repo.yyrd.com/artifactory/repository/</url>"));
        Assert.assertTrue(xml.contains("<url>https://repo.yyrd.com/artifactory/repository</url>"));
        Assert.assertTrue(xml.contains("<activeProfile>jfrog</activeProfile>"));
        Assert.assertFalse(xml.contains("<username>"));
        Assert.assertFalse(xml.contains("<password>"));
    }

    @Test
    public void escapesCredentialsInServerBlockWhenProvided() {
        String xml = BipMavenSettingsService.renderSettingsXml(
                "repo.internal.example.com:8443",
                "dev&admin",
                "p@ss<1>"
        );
        Assert.assertTrue(xml.contains("<url>https://repo.internal.example.com:8443/artifactory/repository/</url>"));
        Assert.assertTrue(xml.contains("<username>dev&amp;admin</username>"));
        Assert.assertTrue(xml.contains("<password>p@ss&lt;1&gt;</password>"));
    }
}
