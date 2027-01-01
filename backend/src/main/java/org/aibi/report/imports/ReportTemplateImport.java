package org.aibi.report.imports;

import java.util.List;

import org.aibi.report.template.ReportTemplate;

/**
 * openapi {@code ReportTemplateImport}: what of a template comes from the file. With a version and without sources it is
 * a valid template in its normal form.
 */
public record ReportTemplateImport(int rowCount, int columnCount, List<ReportTemplate.ColumnWidth> columnWidths,
        List<ReportTemplate.Cell> cells, List<ReportImportNotice> notices) {

    public ReportTemplateImport {
        columnWidths = List.copyOf(columnWidths);
        cells = List.copyOf(cells);
        notices = List.copyOf(notices);
    }

    /** Leaves the cells out: what is in the file must not reach a log (架构 §2.15.16). */
    @Override
    public String toString() {
        return "ReportTemplateImport[rows=" + rowCount + ", columns=" + columnCount + ", cells=" + cells.size() + "]";
    }
}
