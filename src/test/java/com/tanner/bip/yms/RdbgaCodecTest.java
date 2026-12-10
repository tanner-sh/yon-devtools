package com.tanner.bip.yms;

import org.junit.Assert;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

public class RdbgaCodecTest {

    @Test
    public void formatsAndEncodesMultiModuleRdbgaWithExternalOverride() {
        List<RdbgaCodec.RdbgaItem> locals = Arrays.asList(
                new RdbgaCodec.RdbgaItem("yonbip-fi-erm", "yonbip-fi-erm", "192.168.1.50", 62871),
                new RdbgaCodec.RdbgaItem("yonbip-fi-pub", "/yonbip-fi-pub", "192.168.1.50", 62871)
        );
        String external = "yonbip-fi-pub,/yonbip-fi-pub@10.20.30.40:62871;yonbip-sc-order,/sc-order@10.20.30.41:8080";

        String plain = RdbgaCodec.mergeAndFormatPlain(locals, external);
        Assert.assertEquals(
                "yonbip-fi-erm,/yonbip-fi-erm@192.168.1.50:62871;" +
                        "yonbip-fi-pub,/yonbip-fi-pub@10.20.30.40:62871;" +
                        "yonbip-sc-order,/sc-order@10.20.30.41:8080",
                plain
        );

        String encoded = RdbgaCodec.mergeAndEncodeBase64(locals, external);
        String decoded = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
        Assert.assertEquals(plain, decoded);
    }

    @Test
    public void parsesPlainEntriesSafelyIgnoringMalformedSegments() {
        List<RdbgaCodec.RdbgaItem> parsed = RdbgaCodec.parsePlain(
                " modA , /ctxA @ 127.0.0.1 : 62871 ; invalid-entry ; modB,/ctxB@10.0.0.2:9090 ; "
        );
        Assert.assertEquals(2, parsed.size());
        Assert.assertEquals("modA", parsed.get(0).getModule());
        Assert.assertEquals("/ctxA", parsed.get(0).getContext());
        Assert.assertEquals("127.0.0.1", parsed.get(0).getHost());
        Assert.assertEquals(62871, parsed.get(0).getPort());
    }
}
