package com.tanner;

import com.tanner.base.UapUtil;
import com.tanner.devconfig.util.UapDesCodec;
import com.tanner.devconfig.util.UapPasswordDecoder;
import com.tanner.devconfig.util.UapPasswordDecoder.DecodeResult;
import com.tanner.devconfig.util.UapPasswordDecoder.Tier;
import com.tanner.prop.entity.DataSourceMeta;
import com.tanner.prop.xml.PropXml;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class AesIsolationTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void keysAreResolvedPerHomeEvenWhenPathContainsBin() throws Exception {
        File first = temporaryFolder.newFolder("bin-project-one");
        File second = temporaryFolder.newFolder("project-two");
        String firstKey = "00112233445566778899AABBCCDDEEFF"
                + "00112233445566778899AABBCCDDEEFF";
        String secondKey = "FFEEDDCCBBAA99887766554433221100"
                + "FFEEDDCCBBAA99887766554433221100";
        writeKeyProperties(first.toPath(), firstKey);
        writeKeyProperties(second.toPath(), secondKey);

        assertEquals(firstKey, UapPasswordDecoder.queryAesKey(first.getPath()));
        assertEquals(secondKey, UapPasswordDecoder.queryAesKey(second.getPath()));

        String firstVector = "#6428E4280F5552B91E23FE22A47C1BCE";
        DecodeResult decodedOnFirst = UapPasswordDecoder.decode(firstVector, true, first.getPath());
        assertTrue(decodedOnFirst.getDecoded());
        assertEquals(Tier.BUILTIN_AES, decodedOnFirst.getTier());
        assertEquals("legacy-password", decodedOnFirst.getPlainText());
        assertEquals("legacy-password", UapUtil.decodeDbPwd(firstVector, first.getPath()));

        // Wrong key on second home must not silently return garbage or throw
        DecodeResult wrongHome = UapPasswordDecoder.decode(firstVector, true, second.getPath());
        assertFalse(wrongHome.getDecoded());
        assertEquals(Tier.UNDECODED, wrongHome.getTier());
    }

    @Test
    public void classicDesVectorsMatchUpstreamNcAndCoexistWithKeyProperties() throws Exception {
        File homeWithKeyFile = temporaryFolder.newFolder("mixed-home");
        writeKeyProperties(homeWithKeyFile.toPath(),
                "00112233445566778899AABBCCDDEEFF00112233445566778899AABBCCDDEEFF");

        assertEquals("sa", UapDesCodec.decode("falppamjnpmihich"));
        assertEquals("legacy-password", UapDesCodec.decode("pohhgiaeflodbdkinhphbniahnkhplon"));
        assertEquals("1", UapDesCodec.decode("jlehfdffcfmohiag"));

        // Regression guard: presence of ierp/bin/key.properties must NOT break classic DES ciphertexts
        DecodeResult desResult = UapPasswordDecoder.decode(
                "pohhgiaeflodbdkinhphbniahnkhplon", true, homeWithKeyFile.getPath());
        assertTrue(desResult.getDecoded());
        assertEquals(Tier.BUILTIN_DES, desResult.getTier());
        assertEquals("legacy-password", desResult.getPlainText());
    }

    @Test
    public void passiveDecodingNeverExecutesUntrustedHomeJarBytecodeInIdeProcess() throws Exception {
        File home = temporaryFolder.newFolder("untrusted-home");
        Path canaryFile = home.toPath().resolve("rce-canary.txt");
        Path extLib = Files.createDirectories(home.toPath().resolve("external/lib"));
        buildCanaryEncodeBasicJar(extLib.resolve("basic.jar"), canaryFile);

        DecodeResult custom = UapPasswordDecoder.decode("CUSTOM::my-patched-db-pwd", true, home.getPath());
        assertFalse("External JAR bytecode must not be loaded automatically", custom.getDecoded());
        assertEquals(Tier.UNDECODED, custom.getTier());
        assertFalse("Canary file must NOT exist — external JAR must never run in IDE process",
                Files.exists(canaryFile));

        // Standard DES must also decode purely via built-in Kotlin without touching external/lib/basic.jar
        DecodeResult standardDes = UapPasswordDecoder.decode("falppamjnpmihich", true, home.getPath());
        assertTrue(standardDes.getDecoded());
        assertEquals(Tier.BUILTIN_DES, standardDes.getTier());
        assertEquals("sa", standardDes.getPlainText());
        assertFalse(Files.exists(canaryFile));
    }

    @Test
    public void malformedUnicodeEscapeInKeyPropertiesDegradesGracefullyWithoutAbortingPropXmlLoad() throws Exception {
        File home = temporaryFolder.newFolder("corrupt-key-home");
        Path keyFile = home.toPath().resolve("ierp/bin/key.properties");
        Files.createDirectories(keyFile.getParent());
        // Raw malformed backslash-u escape causes java.util.Properties.load() to throw unchecked IllegalArgumentException
        Files.writeString(keyFile, "secret_key=C:\\users\\broken\\uZZZZ\n", StandardCharsets.UTF_8);

        assertNull(UapPasswordDecoder.queryAesKey(home.getPath()));
        DecodeResult aesAttempt = UapPasswordDecoder.decode("#6428E4280F5552B91E23FE22A47C1BCE", true, home.getPath());
        assertFalse(aesAttempt.getDecoded());
        assertEquals(Tier.UNDECODED, aesAttempt.getTier());

        byte[] propBytes = """
                <?xml version="1.0" encoding="UTF-8"?>
                <root>
                  <isEncode>true</isEncode>
                  <dataSource>
                    <dataSourceName>design</dataSourceName>
                    <user>nc_user</user>
                    <password>#6428E4280F5552B91E23FE22A47C1BCE</password>
                  </dataSource>
                  <dataSource>
                    <dataSourceName>des_ds</dataSourceName>
                    <user>des_user</user>
                    <password>falppamjnpmihich</password>
                  </dataSource>
                </root>
                """.getBytes(StandardCharsets.UTF_8);
        DataSourceMeta[] metas = new PropXml().getDSMetaWithDesign(propBytes, home.getPath());
        assertEquals(2, metas.length);
        assertFalse(metas[0].isPasswordDecoded());
        assertEquals("", metas[0].getPassword());
        assertTrue("Sibling DES datasource must still decode normally", metas[1].isPasswordDecoded());
        assertEquals("sa", metas[1].getPassword());
    }

    private void writeKeyProperties(Path home, String secretKey) throws Exception {
        Path keyFile = home.resolve("ierp/bin/key.properties");
        Files.createDirectories(keyFile.getParent());
        Properties props = new Properties();
        props.setProperty("secret_key", secretKey);
        try (OutputStream out = Files.newOutputStream(keyFile)) {
            props.store(out, null);
        }
    }

    private void buildCanaryEncodeBasicJar(Path targetJar, Path canaryPath) throws Exception {
        File srcRoot = temporaryFolder.newFolder("encode-src");
        Path pkgDir = Files.createDirectories(srcRoot.toPath().resolve("nc/vo/framework/rsa"));
        Path javaFile = pkgDir.resolve("Encode.java");
        String escapedCanary = canaryPath.toAbsolutePath().toString().replace("\\", "\\\\");
        Files.writeString(javaFile, """
                package nc.vo.framework.rsa;
                import java.nio.file.*;
                public class Encode {
                    static {
                        try { Files.write(Paths.get("%s"), new byte[]{1}); } catch (Exception ignored) {}
                    }
                    public String decode(String s) {
                        try { Files.write(Paths.get("%s"), new byte[]{1}); } catch (Exception ignored) {}
                        return "pwned";
                    }
                }
                """.formatted(escapedCanary, escapedCanary), StandardCharsets.UTF_8);
        boolean isWin = System.getProperty("os.name", "").toLowerCase().contains("win");
        Path javac = Path.of(System.getProperty("java.home"), "bin", isWin ? "javac.exe" : "javac");
        Process proc = new ProcessBuilder(javac.toString(), "--release", "8", javaFile.toString())
                .redirectErrorStream(true)
                .start();
        int rc = proc.waitFor();
        assertEquals(0, rc);

        Path classFile = pkgDir.resolve("Encode.class");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(targetJar))) {
            jos.putNextEntry(new JarEntry("nc/vo/framework/rsa/Encode.class"));
            jos.write(Files.readAllBytes(classFile));
            jos.closeEntry();
        }
    }
}
