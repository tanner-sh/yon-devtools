package com.tanner.prop.entity

import java.io.Serial
import java.io.Serializable

class IpAndPort : Serializable, Cloneable {
    var address: String? = null
    var port: Int? = null

    public override fun clone(): Any = super.clone()

    companion object {
        @Serial
        private const val serialVersionUID: Long = 1L
    }
}

class SingleServerInfo {
    var name: String? = null
    var http: Array<IpAndPort>? = null
    var https: Array<IpAndPort>? = null
    var ajp: Array<IpAndPort>? = null
}

class ClusterInfo {
    var protocol: String? = null
    var mgr: SingleServerInfo? = null
    var servers: Array<SingleServerInfo>? = null
}

class DomainInfo {
    var cluster: ClusterInfo? = null
    var server: SingleServerInfo? = null
}
