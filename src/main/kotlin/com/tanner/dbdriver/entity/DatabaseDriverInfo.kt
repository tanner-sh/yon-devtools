package com.tanner.dbdriver.entity

class DatabaseDriverInfo {

    var databaseType: String? = null

    // 字段名 driver 需与 prop.xml 节点名一致（XMLToObject 按字段反射赋值），访问器保持 getDatabase/setDatabase
    private var driver: Array<DriverInfo>? = null

    var database: Array<DriverInfo>?
        get() = this.driver
        set(driver) {
            this.driver = driver
        }

    override fun toString(): String {
        return databaseType.orEmpty()
    }
}
