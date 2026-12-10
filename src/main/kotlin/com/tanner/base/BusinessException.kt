package com.tanner.base

open class BusinessException : Exception {

    @JvmField
    var status: Int = 0

    constructor(msg: String?) : super(msg)

    constructor(msg: String?, cause: Throwable?) : super(msg, cause)

    constructor(status: Int, msg: String?) : super(msg) {
        this.status = status
    }

    fun getStatus(): Int {
        return this.status
    }

    fun setStatus(status: Int) {
        this.status = status
    }
}
