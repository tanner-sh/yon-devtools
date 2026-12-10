package com.tanner.datadictionary.entity

class TableInfo() {

    var tableName: String? = null
    private var commentValue: String? = null

    constructor(tableName: String?, comment: String?) : this() {
        this.tableName = tableName
        this.commentValue = comment
    }

    val comment: String
        get() = commentValue ?: ""

    fun setComment(comment: String?) {
        this.commentValue = comment
    }

    override fun toString(): String {
        return "TableInfo{" +
                "tableName='" + tableName + '\'' +
                ", comment='" + commentValue + '\'' +
                '}'
    }

}
