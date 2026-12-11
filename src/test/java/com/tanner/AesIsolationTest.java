package com.tanner;

import com.tanner.base.UapUtil;
import com.tanner.devconfig.util.UapDesCodec;
import com.tanner.devconfig.util.UapPasswordDecoder;
import com.tanner.devconfig.util.UapPasswordDecoder.DecodeResult;
import com.tanner.devconfig.util.UapPasswordDecoder.Tier;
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
    public void tier2ReflectsIntoHomeBasicJarForCustomPatchedEncodeAndReleasesFileHandle() throws Exception {
        File home = temporaryFolder.newFolder("patched-home");
        Path extLib = Files.createDirectories(home.toPath().resolve("external/lib"));
        Path basicJar = extLib.resolve("basic.jar");
        buildCustomEncodeBasicJar(basicJar);

        DecodeResult custom = UapPasswordDecoder.decode("CUSTOM::my-patched-db-pwd", true, home.getPath());
        assertTrue(custom.getDecoded());
        assertEquals(Tier.HOME_JAR_REFLECTION, custom.getTier());
        assertEquals("my-patched-db-pwd", custom.getPlainText());

        // URLClassLoader must be closed immediately so basic.jar can be deleted cleanly
        assertTrue(Files.deleteIfExists(basicJar));
    }

    @Test
    public void tier3GracefullyFlagsUnrecognizedCipherWithoutThrowing() throws Exception {
        File home = temporaryFolder.newFolder("unknown-cipher-home");
        DecodeResult result = UapPasswordDecoder.decode("SM4$UNSUPPORTED_PAYLOAD", true, home.getPath());
        assertFalse(result.getDecoded());
        assertEquals(Tier.UNDECODED, result.getTier());
        assertEquals("", result.getPlainText());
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

    private void buildCustomEncodeBasicJar(Path targetJar) throws Exception {
        File srcRoot = temporaryFolder.newFolder("encode-src");
        Path pkgDir = Files.createDirectories(srcRoot.toPath().resolve("nc/vo/framework/rsa"));
        Path javaFile = pkgDir.resolve("Encode.java");
        Files.writeString(javaFile, """
                package nc.vo.framework.rsa;
                public class Encode {
                    public String decode(String s) {
                        if (s != null && s.startsWith("CUSTOM::")) {
                            return s.substring("CUSTOM::".length());
                        }
                        return "";
                    }
                }
                """, StandardCharsets.UTF_8);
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
