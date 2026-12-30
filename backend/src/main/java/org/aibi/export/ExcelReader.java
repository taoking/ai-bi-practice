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
 * memory. Writes no files, opens no connections, logs nothing.
 */
public final class ExcelReader {

    /** Column widths outside are changed to the nearest (contract {@code COLUMN_WIDTHS}). */
    static final int MIN_COLUMN_WIDTH_PX = 40;
    static final int MAX_COLUMN_WIDTH_PX = 800;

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
        byte[] checked = XlsxPackage.repack(file, deadline);
        try {
            OPCPackage opened = OPCPackage.open(deadline.guard(new ByteArrayInputStream(checked)));
            try {
                return read(opened, limits, deadline);
            } finally {
                opened.revert();
            }
        } catch (IOException | OpenXML4JException e) {
            // broken contents are reported where they are parsed; the package around them is ours
            throw new IllegalStateException("cannot open the repacked workbook", e);
        }
    }

    private static ReadSheet read(OPCPackage opened, ReadLimits limits, Deadline deadline)
            throws IOException, OpenXML4JException {
        XSSFReader workbook = new XSSFReader(opened);
        SheetOutline outline = new SheetOutline(limits.merges(), deadline);
        outline.parse(workbook.getSheet(XlsxPackage.SHEET_RELATIONSHIP_ID));
        // asked for a part that is not there, POI logs a warning
        boolean hasStrings = !opened.getPartsByContentType(XSSFRelation.SHARED_STRINGS.getContentType()).isEmpty();
        SharedStrings strings = SharedStrings.read(hasStrings ? workbook.getSharedStringsData() : null,
                limits.cellTextCodePoints(), deadline);
        SheetCells sheet = new SheetCells(outline, strings, limits, deadline);
        sheet.parse(workbook.getSheet(XlsxPackage.SHEET_RELATIONSHIP_ID));

        List<ReadCell> cells = sheet.cells();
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

        List<ReadNotice> notices = new ArrayList<>();
        addNotice(notices, Code.HIDDEN_ROWS, sheet.hiddenRows());
        addNotice(notices, Code.HIDDEN_COLUMNS, sheet.hiddenColumns());
        addNotice(notices, Code.COLUMN_WIDTHS, changedWidths);
        addNotice(notices, Code.CONTROL_CHARACTERS, sheet.cellsWithControlCharacters());
        return new ReadSheet(rowCount, columnCount, widths, cells, notices);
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

    private static void addNotice(List<ReadNotice> notices, Code code, int count) {
        if (count > 0) {
            notices.add(new ReadNotice(code, count));
        }
    }
}
