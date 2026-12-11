package com.tanner.prop.entity

import com.tanner.devconfig.util.UapPasswordDecoder
import java.io.Serial
import java.io.Serializable

class DataSourceMeta() : Serializable, Cloneable {

    var dataSourceName: String? = "design"
    var oidMark: String? = "ZZ"
    var databaseUrl: String? = "jdbc:sqlserver://127.0.0.1:1433;database=nc50"
    var user: String? = "sa"
    var password: String? = "sa"
    var driverClassName: String? = "component.microsoft.sqlserver.jdbc.SQLServerDriver"
    var databaseType: String? = "SQLSERVER2008"
    var maxCon: Int = 5
    var minCon: Int = 5
    var dataSourceClassName: String? = "nc.bs.mw.ejb.xares.IerpDataSource"
    var xaDataSourceClassName: String? = "nc.bs.mw.ejb.xares.IerpXADataSource"
    var conIncrement: Int = 0
    var conInUse: Int = 0
    var conIdle: Int = 0
    var isBase: Boolean = false

    @Transient
    var isPasswordDecoded: Boolean = true

    @Transient
    var passwordDecodeTier: UapPasswordDecoder.Tier = UapPasswordDecoder.Tier.PLAIN

    constructor(
        adataSourceName: String?,
        aoidMark: String?,
        databaseUrl: String?,
        user: String?,
        password: String?,
        driverClassName: String?,
        databaseType: String?,
        @Suppress("UNUSED_PARAMETER") driverType: String?,
        maxCon: Int,
        minCon: Int
    ) : this() {
        this.dataSourceName = adataSourceName
        this.oidMark = aoidMark
        this.databaseUrl = databaseUrl
        this.user = user
        this.password = password
        this.driverClassName = driverClassName
        this.databaseType = databaseType
        this.maxCon = maxCon
        this.minCon = minCon
    }

    val isDesign: Boolean
        get() = "design" == dataSourceName

    override fun toString(): String = dataSourceName.orEmpty()

    public override fun clone(): Any = super.clone()

    companion object {
        @Serial
        private const val serialVersionUID: Long = 1774004595340815036L
    }
}
