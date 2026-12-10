package com.tanner.bip.client;

import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public class BipEndpointResolverTest {

    @Test
    public void normalizesOriginsAndResolvesFallbackChain() {
        Assert.assertEquals(
                "https://bip.yonyoucloud.com",
                BipEndpointResolver.normalizeOrigin("https://bip.yonyoucloud.com/iuap-apcom-workbench/?a=1")
        );
        Assert.assertEquals(
                "https://10.10.1.8:8443",
                BipEndpointResolver.normalizeOrigin("10.10.1.8:8443/workbench/")
        );
        Assert.assertEquals(
                "https://bip.yonyoucloud.com",
                BipEndpointResolver.resolveYmsCloudOrigin("https://bip.yonyoucloud.com/wb", "")
        );
        Assert.assertEquals(
                "https://yms.yonyoucloud.com",
                BipEndpointResolver.resolveYprOrigin("https://bip.yonyoucloud.com", "https://yms.yonyoucloud.com", "  ")
        );
    }

    @Test
    public void translatesVersionedEndpointsBetweenAkSkAndCookieMode() {
        String v3Url = "https://yms.example.com/iuap-yms-manage/yks-service/v3/res-pool-manager/conf/getConfigData?id=1";
        Assert.assertEquals(
                "https://yms.example.com/iuap-yms-manage/yks-service/v1/res-pool-manager/conf/getConfigData?id=1",
                BipEndpointResolver.translateEndpointUrl(v3Url, BipEndpointResolver.AuthMode.AK_SK)
        );
        Assert.assertEquals(
                v3Url,
                BipEndpointResolver.translateEndpointUrl(v3Url, BipEndpointResolver.AuthMode.COOKIE)
        );
    }

    @Test
    public void buildsConfigPullAndNodeMappingUrls() {
        List<String> candidates = BipEndpointResolver.buildYmsConfigPullCandidateUrls(
                "https://yms.example.com/",
                "dev",
                Arrays.asList("yonbip-fi-erm", "yonbip-fi-pub")
        );
        Assert.assertEquals(2, candidates.size());
        Assert.assertEquals(
                "https://yms.example.com/iuap-yms-manage/confcenter/api/v2/config/new/file?env=dev&version=2.0.0&c_isolate=default&apps=yonbip-fi-erm%2Cyonbip-fi-pub",
                candidates.get(0)
        );
        Assert.assertEquals(
                "https://yms.example.com/confcenter/api/v2/config/new/file?env=dev&version=2.0.0&c_isolate=default&apps=yonbip-fi-erm%2Cyonbip-fi-pub",
                candidates.get(1)
        );
        Assert.assertEquals(
                candidates.get(0),
                BipEndpointResolver.buildYmsConfigPullUrl(
                        "https://yms.example.com/",
                        "dev",
                        Arrays.asList("yonbip-fi-erm", "yonbip-fi-pub")
                )
        );
        Assert.assertEquals(
                "https://yms.example.com/iuap-yms-manage/confcenter/web/v2/config/new/file?env=dev",
                BipEndpointResolver.translateEndpointUrl(
                        "https://yms.example.com/iuap-yms-manage/confcenter/api/v2/config/new/file?env=dev",
                        BipEndpointResolver.AuthMode.COOKIE
                )
        );

        String mappingUrl = BipEndpointResolver.buildIpNodeMappingUrl("https://yms.example.com", "test");
        Assert.assertEquals(
                "https://yms.example.com/iuap-yms-manage/app-manage/v3/baremetal/queryNodeMappingByApp?envCode=test",
                mappingUrl
        );
    }
}
