package com.tanner.dbdriver.entity

class DatabaseDriverInfo {

    var databaseType: String? = null

    var database: Array<DriverInfo>? = null

    override fun toString(): String {
        return databaseType.orEmpty()
    }
}
