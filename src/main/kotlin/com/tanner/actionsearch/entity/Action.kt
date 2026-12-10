package com.tanner.actionsearch.entity

class Action(
    var name: String?,
    var label: String?,
    var clazz: String?
) {

    constructor() : this(null, null, null)

    override fun toString(): String {
        return "Action{" +
                "name='" + name + '\'' +
                ", label='" + label + '\'' +
                ", clazz='" + clazz + '\'' +
                '}'
    }
}
