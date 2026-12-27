package org.aibi.report.render;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import org.aibi.export.TabularAlign;
import org.aibi.export.TabularBorder;
import org.aibi.export.TabularBorders;
import org.aibi.export.TabularCell;
import org.aibi.export.TabularCellStyle;
import org.aibi.export.TabularMerge;
import org.aibi.export.TabularNumberFormat;
import org.aibi.export.TabularPage;
import org.aibi.export.TabularSheet;
import org.aibi.export.TabularTimeGrain;
import org.aibi.report.template.ReportTemplate.Border;
import org.aibi.report.template.ReportTemplate.Borders;
import org.aibi.report.template.ReportTemplate.NumberFormat;
import org.aibi.report.template.ReportTemplate.Orientation;

/** Turns the rendered page into a sheet (架构 §2.15.6, §2.15.13). */
final class ReportExportAdapter {

    /**
     * The browser shows its own local time; the file cannot know it, so it names the zone. With the offset too: when
     * daylight saving time ends, an hour comes twice.
     */
    private static final DateTimeFormatter GENERATED_AT =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss'（'VV'，UTC'xxx'）'");

    private ReportExportAdapter() {
    }

    /**
     * Cells, merges and column widths one to one, only booleans become the text that the page shows; below them the
     * query time, then the notices of the result.
     *
     * @param zone of the query time (架构 §2.8.6)
     */
    static TabularSheet toSheet(String reportName, ReportResult result, ZoneId zone) {
        List<TabularCellStyle> styles = result.styles().stream().map(ReportExportAdapter::style).toList();
        List<TabularCell> cells = new ArrayList<>(result.cells().size());
        List<TabularMerge> merges = new ArrayList<>();
        for (ReportResult.Cell cell : result.cells()) {
            cells.add(new TabularCell(cell.row(), cell.column(), value(cell.value()), styles.get(cell.style())));
            if (cell.rowSpan() != null || cell.columnSpan() != null) {
                merges.add(TabularMerge.ofSpan(cell.row(), cell.column(), cell.rowSpan() == null ? 1 : cell.rowSpan(),
                        cell.columnSpan() == null ? 1 : cell.columnSpan()));
            }
        }
        List<String> footer = new ArrayList<>(1 + result.notices().size());
        footer.add("取数时间：" + GENERATED_AT.format(result.generatedAt().atZone(zone)));
        result.notices().forEach(notice -> footer.add(notice.message()));
        return new TabularSheet(reportName, result.rowCount(), result.columnCount(), result.columnWidths(), cells,
                merges, footer, page(result.page()));
    }

    private static Object value(Object value) {
        return value instanceof Boolean b ? ParameterResolver.formatBoolean(b) : value;
    }

    private static TabularCellStyle style(ReportResult.Style style) {
        NumberFormat format = style.numberFormat();
        return new TabularCellStyle(style.dataType(),
                style.timeGrain() == null ? null : TabularTimeGrain.valueOf(style.timeGrain().name()),
                format == null ? null : new TabularNumberFormat(
                        TabularNumberFormat.Type.valueOf(format.type().name()), format.decimals(), format.grouping()),
                style.align() == null ? null : TabularAlign.valueOf(style.align().name()),
                Boolean.TRUE.equals(style.bold()), Boolean.TRUE.equals(style.italic()), style.fontSize(),
                style.color(), style.backgroundColor(), borders(style.borders()));
    }

    private static TabularBorders borders(Borders b) {
        return b == null ? null
                : new TabularBorders(border(b.top()), border(b.right()), border(b.bottom()), border(b.left()));
    }

    private static TabularBorder border(Border b) {
        return b == null ? null : new TabularBorder(TabularBorder.Line.valueOf(b.style().name()), b.color());
    }

    private static TabularPage page(ReportResult.Page page) {
        ReportResult.Margins margins = page.margins();
        ReportResult.HeaderRows header = page.headerRows();
        return new TabularPage(TabularPage.Paper.valueOf(page.paper().name()), page.orientation() == Orientation.LANDSCAPE,
                margins.top(), margins.right(), margins.bottom(), margins.left(),
                header == null ? null : header.from(), header == null ? null : header.to(), page.gridLines());
    }
}
