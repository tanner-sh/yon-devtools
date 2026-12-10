package com.tanner.datadictionary.entity

class ColumnInfo() {

    var columnId: Int = 0//序号
    private var columnNameValue: String? = null//列名
    private var typeValue: String? = null//数据库类型
    private var nullAbleValue: String? = null//可空
    private var defaultValueValue: String? = null//默认值
    private var commentValue: String? = null//注释
    var enumValue: String? = null//枚举

    constructor(
        columnId: Int,
        columnName: String?,
        type: String?,
        nullAble: String?,
        defaultValue: String?,
        comment: String?,
        enumValue: String?
    ) : this() {
        this.columnId = columnId
        this.columnNameValue = columnName
        this.typeValue = type
        this.nullAbleValue = nullAble
        this.defaultValueValue = defaultValue
        this.commentValue = comment
        this.enumValue = enumValue
    }

    val columnName: String
        get() = columnNameValue ?: ""

    fun setColumnName(columnName: String?) {
        this.columnNameValue = columnName
    }

    val type: String
        get() = typeValue ?: ""

    fun setType(type: String?) {
        this.typeValue = type
    }

    val nullAble: String
        get() = nullAbleValue ?: ""

    fun setNullAble(nullAble: String?) {
        this.nullAbleValue = nullAble
    }

    val defaultValue: String
        get() = defaultValueValue ?: ""

    fun setDefaultValue(defaultValue: String?) {
        this.defaultValueValue = defaultValue
    }

    val comment: String
        get() = commentValue ?: ""

    fun setComment(comment: String?) {
        this.commentValue = comment
    }

    override fun toString(): String {
        return "ColumnInfo{" +
                "columnId=" + columnId +
                ", columnName='" + columnNameValue + '\'' +
                ", type='" + typeValue + '\'' +
                ", nullAble='" + nullAbleValue + '\'' +
                ", defaultValue='" + defaultValueValue + '\'' +
                ", comment='" + commentValue + '\'' +
                ", enumValue='" + enumValue + '\'' +
                '}'
    }
}
