package org.aibi.report.imports;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.export.ExcelReader;
import org.aibi.export.ReadCell;
import org.aibi.export.ReadLimits;
import org.aibi.export.ReadSheet;
import org.aibi.export.SheetTooLargeException;
import org.aibi.export.SheetUnreadableException;
import org.aibi.export.TabularBorder;
import org.aibi.export.TabularBorders;
import org.aibi.export.TabularCellStyle;
import org.aibi.report.template.ReportInvalidDetails;
import org.aibi.report.template.ReportProblem;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTooLargeDetails;
import org.aibi.report.template.TemplateNormalizer;
import org.aibi.report.template.TemplateParser;
import org.aibi.report.template.TemplateValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Turns an uploaded {@code .xlsx} into cells of a template (openapi {@code importReportTemplate}, 架构 §2.15.16). Saves
 * nothing. Nothing of the file reaches the log or an error, except the position of a cell.
 */
@Component
public class TemplateImport {

    private static final Logger log = LoggerFactory.getLogger(TemplateImport.class);

    /** Whatever a saved template may have, so that nothing is imported that cannot be saved. */
    static final ReadLimits LIMITS = new ReadLimits(TemplateParser.MAX_ROWS, TemplateParser.MAX_COLUMNS,
            TemplateParser.MAX_CELLS, TemplateParser.MAX_CELLS, TemplateParser.MAX_TEXT_LENGTH,
            TemplateNormalizer.MAX_BYTES, Duration.ofSeconds(5));
    /** More than this is imported with a notice: binding data and adding conditions make the template larger. */
    static final int NEAR_LIMIT_BYTES = 400 * 1024;

    private final ImportSlots slots;
    private final ExcelReader reader;

    TemplateImport(ImportSlots slots, ExcelReader reader) {
        this.slots = slots;
        this.reader = reader;
    }

    /**
     * @param file read completely before, so that a slow upload holds no slot
     * @throws ApiException 503 {@code IMPORT_BUSY}; 422 {@code REPORT_IMPORT_INVALID} or {@code REPORT_TOO_LARGE}
     */
    public ReportTemplateImport read(byte[] file) {
        return slots.run(() -> readAndLog(file));
    }

    private ReportTemplateImport readAndLog(byte[] file) {
        long start = System.nanoTime();
        try {
            ReportTemplateImport imported = readOrRefuse(file);
            log.info("report.template_imported fileBytes={} rows={} columns={} cells={} durationMs={}", file.length,
                    imported.rowCount(), imported.columnCount(), imported.cells().size(), millisSince(start));
            return imported;
        } catch (ApiException refused) {
            log.info("report.template_import_refused reason={} fileBytes={} durationMs={}", reason(refused), file.length,
                    millisSince(start));
            throw refused;
        }
    }

    /** The exceptions of the reader become those of the contract here, without them as the cause. */
    private ReportTemplateImport readOrRefuse(byte[] file) {
        ReadSheet sheet;
        try {
            sheet = reader.read(file, LIMITS);
        } catch (SheetUnreadableException e) {
            throw ReportImportInvalidDetails.exception(e);
        } catch (SheetTooLargeException e) {
            throw ImportTooLarge.exception(e);
        }
        ReportTemplate template = normalize(template(sheet));
        requireValid(template);

        List<ReportImportNotice> notices = new ArrayList<>(sheet.notices().stream().map(ReportImportNotice::of).toList());
        long bytes = TemplateNormalizer.bytes(template);
        if (bytes > NEAR_LIMIT_BYTES) {
            notices.add(ReportImportNotice.sizeNearLimit(bytes));
        }
        return new ReportTemplateImport(template.rowCount(), template.columnCount(), template.columnWidths(),
                template.cells(), notices);
    }

    private static Enum<?> reason(ApiException refused) {
        return refused.details() instanceof ReportImportInvalidDetails invalid ? invalid.reason()
                : ((ReportTooLargeDetails) refused.details()).limit();
    }

    private static long millisSince(long start) {
        return Duration.ofNanos(System.nanoTime() - start).toMillis();
    }

    /** With the same code as when it is saved, but the message there speaks of filter values. */
    private static ReportTemplate normalize(ReportTemplate template) {
        try {
            return TemplateNormalizer.normalize(template);
        } catch (ApiException e) {
            if (e.code() == ErrorCode.REPORT_TOO_LARGE) {
                throw ImportTooLarge.bytes();
            }
            throw e;
        }
    }

    /** What the reader returns is always valid; if not, that is our mistake (500) and not one of the user. */
    private static void requireValid(ReportTemplate template) {
        try {
            TemplateValidator.validate(template, Map.of());
        } catch (ApiException e) {
            String reasons = e.details() instanceof ReportInvalidDetails invalid
                    ? invalid.problems().stream().map(ReportProblem::reason).distinct().toList().toString() : "";
            throw new IllegalStateException("the imported cells are no valid template: " + e.code() + " " + reasons);
        }
    }

    // ---- cells ------------------------------------------------------------------------------------

    private static ReportTemplate template(ReadSheet sheet) {
        List<ReportTemplate.ColumnWidth> widths = new ArrayList<>();
        for (int i = 0; i < sheet.columnWidthsPx().size(); i++) {
            Integer width = sheet.columnWidthsPx().get(i);
            if (width != null) {
                widths.add(new ReportTemplate.ColumnWidth(i + 1, width));
            }
        }
        return new ReportTemplate(ReportTemplate.VERSION, sheet.rowCount(), sheet.columnCount(), List.of(), widths,
                List.of(), sheet.cells().stream().map(TemplateImport::cell).toList());
    }

    /** What is the default here is left out by {@link TemplateNormalizer}. */
    private static ReportTemplate.Cell cell(ReadCell cell) {
        return new ReportTemplate.Cell(UUID.randomUUID().toString(), cell.row(), cell.column(), cell.rowSpan(),
                cell.columnSpan(), null, null, null, style(cell.style()), new ReportTemplate.Text(cell.text()));
    }

    private static ReportTemplate.CellStyle style(TabularCellStyle style) {
        return new ReportTemplate.CellStyle(null,
                style.align() == null ? null : ReportTemplate.TextAlign.valueOf(style.align().name()), style.bold(),
                style.italic(), style.fontSizePt(), style.color(), style.backgroundColor(), borders(style.borders()));
    }

    private static ReportTemplate.Borders borders(TabularBorders borders) {
        return borders == null ? null : new ReportTemplate.Borders(border(borders.top()), border(borders.right()),
                border(borders.bottom()), border(borders.left()));
    }

    private static ReportTemplate.Border border(TabularBorder border) {
        return border == null ? null
                : new ReportTemplate.Border(ReportTemplate.BorderStyle.valueOf(border.line().name()), border.color());
    }
}
