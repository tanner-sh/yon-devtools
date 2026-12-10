package com.tanner.datadictionary.tool;

import com.tanner.datadictionary.entity.AggTable;

import java.nio.file.Path;
import java.util.List;

public class PdfBuilder implements IExportBuilder {

    @Override
    public void build(List<AggTable> aggTableList, String exportDirPath) throws Exception {
        JcefPdfExporter.exportDataDictionaryPdf(
                aggTableList,
                Path.of(exportDirPath, "datadictionary.pdf")
        );
    }
}
