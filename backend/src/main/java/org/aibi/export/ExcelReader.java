package org.aibi.export;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

import org.aibi.export.ReadNotice.Code;
import org.aibi.export.SheetUnreadableException.Reason;
import org.apache.poi.openxml4j.exceptions.OpenXML4JException;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.xssf.eventusermodel.XSSFReader;
import org.apache.poi.xssf.usermodel.XSSFRelation;

/**
 * Reads the first visible worksheet of an untrusted {@code .xlsx} (架构 §2.16.4, ADR-009).
 *
 * <p>Nothing in the file is trusted, neither sizes nor names. It is first unpacked with limits, then POI gets a new
 * package with the checked contents, and the worksheet is streamed; {@code XSSFWorkbook} would hold all of it in
 * memory. Of POI only the package and the number formats are used (ADR-009). Writes no files, opens no connections, logs
 * nothing.
 */
public final class ExcelReader {

    /** Column widths outside are changed to the nearest (contract {@code COLUMN_WIDTHS}). */
    static final int MIN_COLUMN_WIDTH_PX = 40;
    static final int MAX_COLUMN_WIDTH_PX = 800;
    /** The same for font sizes (contract {@code FONT_SIZES}). */
    static final int MIN_FONT_SIZE_PT = 6;
    static final int MAX_FONT_SIZE_PT = 72;

    private final LongSupplier nanoTime;

    public ExcelReader() {
        this(System::nanoTime);
    }

    /** For tests of the timeout. */
    ExcelReader(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    /**
     * @throws SheetUnreadableException if the file is not a workbook that can be imported
     * @throws SheetTooLargeException   if the worksheet exceeds {@code limits}; there is no partial result
     */
    public ReadSheet read(byte[] file, ReadLimits limits) {
        Deadline deadline = new Deadline(nanoTime, limits.timeout());
        XlsxPackage.Contents checked = XlsxPackage.repack(file, deadline);
        try {
            OPCPackage opened = OPCPackage.open(deadline.guard(new ByteArrayInputStream(checked.file())));
            try {
                return read(opened, checked, limits, deadline);
            } finally {
                opened.revert();
            }
        } catch (IOException | OpenXML4JException e) {
            // broken contents are reported where they are parsed; the package around them is ours
            throw new IllegalStateException("cannot open the repacked workbook", e);
        }
    }

    private static ReadSheet read(OPCPackage opened, XlsxPackage.Contents checked, ReadLimits limits,
            Deadline deadline) throws IOException, OpenXML4JException {
        XSSFReader workbook = new XSSFReader(opened);
        // asked for a part that is not there, POI logs a warning
        StyleSheet styles = StyleSheet.read(has(opened, XSSFRelation.STYLES) ? workbook.getStylesData() : null,
                has(opened, XSSFRelation.THEME) ? workbook.getThemesData() : null, deadline);
        SheetOutline outline = new SheetOutline(limits.merges(), styles, deadline);
        outline.parse(workbook.getSheet(XlsxPackage.SHEET_RELATIONSHIP_ID));
        SharedStrings strings = SharedStrings.read(
                has(opened, XSSFRelation.SHARED_STRINGS) ? workbook.getSharedStringsData() : null,
                limits.cellTextCodePoints(), styles.colors(), deadline);
        SheetCells sheet = new SheetCells(outline, strings, styles, checked.date1904(), limits, deadline);
        sheet.parse(workbook.getSheet(XlsxPackage.SHEET_RELATIONSHIP_ID));

        List<ReadCell> cells = sheet.takeCells();
        if (cells.isEmpty()) {
            throw new SheetUnreadableException(Reason.NO_CONTENT);
        }
        int rowCount = cells.stream().mapToInt(cell -> cell.row() + cell.rowSpan() - 1).max().getAsInt();
        int columnCount = cells.stream().mapToInt(cell -> cell.column() + cell.columnSpan() - 1).max().getAsInt();

        List<Integer> stored = widths(outline, columnCount);
        List<Integer> widths = new ArrayList<>();
        int changedWidths = 0;
        for (Integer width : stored) {
            Integer allowed = width == null ? null : Math.clamp(width, MIN_COLUMN_WIDTH_PX, MAX_COLUMN_WIDTH_PX);
            widths.add(allowed);
            if (width != null && !width.equals(allowed)) {
                changedWidths++;
            }
        }
        return new ReadSheet(rowCount, columnCount, widths, cells, notices(checked, outline, sheet, changedWidths));
    }

    private static boolean has(OPCPackage opened, XSSFRelation part) {
        return !opened.getPartsByContentType(part.getContentType()).isEmpty();
    }

    private static List<ReadNotice> notices(XlsxPackage.Contents checked, SheetOutline outline, SheetCells sheet,
            int changedWidths) {
        CellStyles styles = sheet.cellStyles();
        List<ReadNotice> notices = new ArrayList<>();
        for (Code code : Code.values()) {
            Integer count = switch (code) {
                case FORMULAS -> sheet.formulas();
                case COVERED_TEXT -> sheet.coveredTexts();
                case HIDDEN_ROWS -> sheet.hiddenRows();
                case HIDDEN_COLUMNS -> sheet.hiddenColumns();
                case OTHER_SHEETS -> checked.otherSheets();
                case CONDITIONAL_FORMATS -> outline.conditionalFormats();
                case BORDER_STYLES -> styles.borderStyles();
                case FILL_PATTERNS -> styles.fillPatterns();
                case ALIGNMENTS -> styles.alignments();
                case FONT_SIZES -> styles.fontSizes();
                case COLUMN_WIDTHS -> changedWidths;
                case NUMBER_FORMATS -> sheet.unknownFormats();
                case CONTROL_CHARACTERS -> sheet.cellsWithControlCharacters();
                case IMAGES_OR_CHARTS, COMMENTS, DATA_VALIDATIONS, ROW_COLUMN_STYLES, TEXT_EFFECTS -> null;
            };
            boolean isThere = switch (code) {
                case IMAGES_OR_CHARTS -> checked.hasImages();
                case COMMENTS -> checked.hasComments();
                case DATA_VALIDATIONS -> outline.hasDataValidations();
                case ROW_COLUMN_STYLES -> outline.hasRowOrColumnStyles();
                case TEXT_EFFECTS -> styles.hasTextEffects();
                default -> count > 0;
            };
            if (isThere) {
                notices.add(new ReadNotice(code, count));
            }
        }
        return notices;
    }

    /** Of the visible columns up to {@code columnCount}; files often set widths far beyond. */
    private static List<Integer> widths(SheetOutline outline, int columnCount) {
        List<Integer> widths = new ArrayList<>();
        for (int column = 1; widths.size() < columnCount; column++) {
            if (!outline.columns().isHidden(column)) {
                widths.add(outline.widthOf(column));
            }
        }
        return widths;
    }
}
