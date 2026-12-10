package com.tanner.datadictionary.tool

import com.tanner.datadictionary.entity.AggTable

interface IExportBuilder {

    @Throws(Exception::class)
    fun build(aggTableList: List<AggTable>, exportDirPath: String)

}
