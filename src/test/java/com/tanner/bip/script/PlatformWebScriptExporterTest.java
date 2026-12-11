package com.tanner.bip.script;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.tanner.base.BusinessException;
import com.tanner.bip.client.BipHttpClient;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class PlatformWebScriptExporterTest {

    @Test
    public void buildsUiMetaExportUrlAndPayload() throws Exception {
        String url = PlatformWebScriptExporter.buildUiMetaExportUrl("https://c2.yonyoucloud.com/");
        assertEquals("https://c2.yonyoucloud.com/iuap-metadata-ui/rest/uimeta/v1/publish/exportMongoZip", url);

        String json = PlatformWebScriptExporter.buildUiMetaRequestJson(
                "yonbip-fi-arap",
                List.of("arap_paybill_card", "arap_paybill_list"),
                List.of("ynf_pay_01")
        );
        JsonObject parsed = JsonParser.parseString(json).getAsJsonObject();
        assertEquals("yonbip-fi-arap", parsed.get("ownDomain").getAsString());
        assertEquals(2, parsed.getAsJsonArray("ypdBillNoList").size());
        assertEquals("ynf_pay_01", parsed.getAsJsonArray("ynfBillNoList").get(0).getAsString());
    }

    @Test
    public void buildsMetadataComponentDownloadUrlWithMetadataToolsTag() throws Exception {
        String url = PlatformWebScriptExporter.buildMetadataComponentUrl(
                "https://c2.yonyoucloud.com",
                "com.yonyou.fi.voucher",
                "sec-01"
        );
        assertEquals(
                "https://c2.yonyoucloud.com/iuap-metadata-base/ext/deploy/downloadByComponent?uri=com.yonyou.fi.voucher&secret=sec-01&fromApp=metadataTools",
                url
        );
    }

    @Test
    public void splitsMultiLineAndCommaSeparatedCodesCleanly() {
        List<String> tokens = PlatformWebScriptExporter.splitMultiValueInput("bill_a, bill_b;\nbill_c\r\n  ");
        assertEquals(List.of("bill_a", "bill_b", "bill_c"), tokens);
    }

    @Test
    public void validatesWebQueryResponseAndDetectsPlatformErrorCodes() throws Exception {
        BipHttpClient.BinaryResponse okResp = new BipHttpClient.BinaryResponse(
                200,
                "application/json",
                "{\"code\":\"200\",\"data\":{\"list\":[]}}".getBytes(StandardCharsets.UTF_8)
        );
        PlatformWebScriptExporter.validateWebQueryResponseOrThrow(okResp);

        BipHttpClient.BinaryResponse errResp = new BipHttpClient.BinaryResponse(
                200,
                "application/json",
                "{\"code\":\"401\",\"message\":\"yht_access_token 已过期\"}".getBytes(StandardCharsets.UTF_8)
        );
        try {
            PlatformWebScriptExporter.validateWebQueryResponseOrThrow(errResp);
            fail("Expected BusinessException on code 401");
        } catch (BusinessException ex) {
            assertTrue(ex.getMessage().contains("yht_access_token 已过期"));
        }
    }

    @Test
    public void disambiguatesCollidingSanitizedMetadataComponentFileNames() {
        java.util.Set<String> used = new java.util.HashSet<>();
        String first = PlatformWebScriptExporter.allocateUniqueMetadataFileName("fi/voucher", "xml", used);
        String second = PlatformWebScriptExporter.allocateUniqueMetadataFileName("fi:voucher", "xml", used);
        String third = PlatformWebScriptExporter.allocateUniqueMetadataFileName("fi?voucher", "xml", used);

        assertEquals("fi_voucher.xml", first);
        org.junit.Assert.assertNotEquals("Colliding sanitized URIs must not overwrite the first output file", first, second);
        org.junit.Assert.assertNotEquals(second, third);
        assertTrue(second.startsWith("fi_voucher_") && second.endsWith(".xml"));
        assertTrue(third.startsWith("fi_voucher_") && third.endsWith(".xml"));
        assertEquals(3, used.size());
    }
}
