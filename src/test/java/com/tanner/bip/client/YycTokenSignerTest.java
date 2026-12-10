package com.tanner.bip.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Assert;
import org.junit.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

public class YycTokenSignerTest {

    @Test
    public void floorsTimestampToTenMinuteBoundary() {
        TimeZone tz = TimeZone.getTimeZone("GMT+8");
        Calendar cal = Calendar.getInstance(tz);
        cal.set(2026, Calendar.DECEMBER, 10, 15, 37, 49);
        cal.set(Calendar.MILLISECOND, 823);

        String accessTs = YycTokenSigner.computeAccessTs(cal.getTimeInMillis(), tz);

        Calendar expected = Calendar.getInstance(tz);
        expected.set(2026, Calendar.DECEMBER, 10, 15, 30, 0);
        expected.set(Calendar.MILLISECOND, 0);
        Assert.assertEquals(Long.toString(expected.getTimeInMillis()), accessTs);
    }

    @Test
    public void stripsTrailingSlashesInSignKeyAndKeepsDomainClaim() throws Exception {
        String ak = "test-ak";
        String sk = "test-sk";
        String ts = "1765351800000";
        String domainWithSlash = "https://bip.example.com/api/v2/config///";

        String signKey = YycTokenSigner.buildSignKey(ak, sk, ts, domainWithSlash);

        String raw = ak + sk + ts + "https://bip.example.com/api/v2/config";
        byte[] sha = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
        String expectedKey = Base64.getEncoder().encodeToString(sha);
        Assert.assertEquals(expectedKey, signKey);
    }

    @Test
    public void signsQueryParamsExcludesYycTokenAndTruncatesLargeParam() throws Exception {
        TimeZone tz = TimeZone.getTimeZone("UTC");
        long fixedNow = 1765352399123L; // -> floored to 1765351800000 (epoch sec 1765351800)
        String expectedTs = YycTokenSigner.computeAccessTs(fixedNow, tz);

        String largeValue = "x".repeat(1024);
        URI uri = URI.create(
                "https://bip.example.com/api/v2/config/new/file?env=dev&YYCtoken=oldToken&tag=a&tag=b&big=" + largeValue
        );
        Map<String, List<String>> formParams = Collections.singletonMap("c_isolate", Collections.singletonList("default"));

        String jwt = YycTokenSigner.signUri("myAk", "mySk", uri, formParams, fixedNow, tz);
        String[] parts = jwt.split("\\.");
        Assert.assertEquals(3, parts.length);

        String headerJson = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
        JsonObject header = JsonParser.parseString(headerJson).getAsJsonObject();
        Assert.assertEquals("HS256", header.get("alg").getAsString());
        Assert.assertEquals("JWT", header.get("typ").getAsString());

        String payloadJson = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        JsonObject payload = JsonParser.parseString(payloadJson).getAsJsonObject();
        Assert.assertEquals("myAk", payload.get("iss").getAsString());
        Assert.assertEquals("https://bip.example.com/api/v2/config/new/file", payload.get("sub").getAsString());
        Assert.assertEquals(Long.parseLong(expectedTs) / 1000L, payload.get("iat").getAsLong());
        Assert.assertEquals(Long.parseLong(expectedTs) / 1000L, payload.get("exp").getAsLong());
        Assert.assertEquals("dev", payload.get("env").getAsString());
        Assert.assertEquals("default", payload.get("c_isolate").getAsString());
        Assert.assertFalse(payload.has("YYCtoken"));
        Assert.assertEquals(Integer.toString(largeValue.hashCode()), payload.get("big").getAsString());
        Assert.assertEquals(2, payload.getAsJsonArray("tag").size());
        Assert.assertEquals("a", payload.getAsJsonArray("tag").get(0).getAsString());
        Assert.assertEquals("b", payload.getAsJsonArray("tag").get(1).getAsString());

        // Verify HMAC-SHA256 signature
        String signKey = YycTokenSigner.buildSignKey("myAk", "mySk", expectedTs, "https://bip.example.com/api/v2/config/new/file");
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(signKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String expectedSig = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal((parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8)));
        Assert.assertEquals(expectedSig, parts[2]);
    }
}
