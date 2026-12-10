package com.tanner.dbdriver.entity

class DriverInfo {

    var driverType: String? = null

    var driverLib: String? = null

    var driverClass: String? = null

    var driverUrl: String? = null

    var maxCon: Int? = null

    var minCon: Int? = null

    override fun toString(): String {
        return driverType.orEmpty()
    }
}
