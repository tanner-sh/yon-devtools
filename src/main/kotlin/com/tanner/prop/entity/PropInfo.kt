package com.tanner.prop.entity

import com.tanner.devconfig.util.UapPasswordDecoder

class PropInfo {

    var isEnableHotDeploy: Boolean = false
    var domain: DomainInfo? = null
    var isEncode: Boolean = false
    var rawDataSources: Array<DataSourceMeta>? = null
    var fdbPath: String? = null
    var tokenSeed: String? = null
    var priviledgedToken: String? = null

    fun getDataSource(uapHomePath: String?): Array<DataSourceMeta> {
        val sources = rawDataSources ?: return emptyArray()
        return Array(sources.size) { index ->
            val cloned = sources[index].clone() as DataSourceMeta
            val decodeResult = UapPasswordDecoder.decode(cloned.password, isEncode, uapHomePath)
            cloned.password = decodeResult.plainText
            cloned.isPasswordDecoded = decodeResult.decoded
            cloned.passwordDecodeTier = decodeResult.tier
            cloned
        }
    }
}
