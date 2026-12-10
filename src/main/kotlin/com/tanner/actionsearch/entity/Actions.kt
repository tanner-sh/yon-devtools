package com.tanner.actionsearch.entity

class Actions(var actions: List<Action>?) {

    constructor() : this(null)

    override fun toString(): String {
        return "Actions{" +
                "actions=" + actions +
                '}'
    }
}
