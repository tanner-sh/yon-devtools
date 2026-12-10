package com.tanner.datadictionary.tool

import com.tanner.datadictionary.entity.AggTable
import java.nio.file.Path

class PdfBuilder : IExportBuilder {

    @Throws(Exception::class)
    override fun build(aggTableList: List<AggTable>, exportDirPath: String) {
        JcefPdfExporter.exportDataDictionaryPdf(
            aggTableList,
            Path.of(exportDirPath, "datadictionary.pdf")
        )
    }
}
