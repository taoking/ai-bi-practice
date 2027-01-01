package org.aibi.report.imports;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.aibi.common.type.DataType;
import org.aibi.export.ExcelExporter;
import org.aibi.export.TabularBorder;
import org.aibi.export.TabularBorders;
import org.aibi.export.TabularCell;
import org.aibi.export.TabularCellStyle;
import org.aibi.export.TabularMerge;
import org.aibi.export.TabularSheet;

/** Files to import: written by our own export, by LibreOffice, and a hostile one. */
public final class ExcelFiles {

    private static final String MAIN = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    private static final String PACKAGE = "http://schemas.openxmlformats.org/package/2006/";
    private static final String RELATIONSHIPS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    private static final TabularBorder LINE = new TabularBorder(TabularBorder.Line.THIN, "#FF0000");

    /** Borders on all sides, both colors and bold: about the most a cell can have. */
    public static final TabularCellStyle FRAMED = new TabularCellStyle(DataType.STRING, null, null, null, true, false,
            null, "#123456", "#FFEE00", new TabularBorders(LINE, LINE, LINE, LINE));

    private ExcelFiles() {
    }

    public static byte[] export(List<TabularCell> cells, List<TabularMerge> merges) {
        int rows = Math.max(cells.stream().mapToInt(TabularCell::row).max().orElse(1),
                merges.stream().mapToInt(TabularMerge::lastRow).max().orElse(1));
        int columns = Math.max(cells.stream().mapToInt(TabularCell::column).max().orElse(1),
                merges.stream().mapToInt(TabularMerge::lastColumn).max().orElse(1));
        return new ExcelExporter().exportXlsx(new TabularSheet("secret-sheet", rows, columns, null, cells, merges,
                List.of()));
    }

    public static byte[] export(TabularCell... cells) {
        return export(List.of(cells), List.of());
    }

    public static TabularCell text(int row, int column, String text) {
        return new TabularCell(row, column, text, TabularCellStyle.DEFAULT_STRING);
    }

    /** That many {@link #FRAMED} cells in rows of 50, the first with {@code text}. */
    public static byte[] framed(int count, String text) {
        List<TabularCell> cells = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            cells.add(new TabularCell(i / 50 + 1, i % 50 + 1, i == 0 ? text : null, FRAMED));
        }
        return export(cells, List.of());
    }

    /** Made with LibreOffice 26.8.3 from {@code form.fods}: {@code soffice --headless --convert-to xlsx form.fods}. */
    public static byte[] libreOffice() throws IOException {
        try (var file = ExcelFiles.class.getResourceAsStream("/report-import/form.xlsx")) {
            return file.readAllBytes();
        }
    }

    /**
     * 20 KB that take as long as they can: 230 nested elements with 500 namespaces each (迭代计划 §6.1). Refused either
     * because there is nothing in it or because the time is over, depending on the machine and the patch of the JDK.
     */
    public static byte[] slow() throws IOException {
        StringBuilder namespaces = new StringBuilder();
        for (int i = 0; i < 500; i++) {
            namespaces.append(" xmlns:n").append(i).append("=\"u\"");
        }
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(file)) {
            part(zip, "[Content_Types].xml", "<Types xmlns=\"" + PACKAGE + "content-types\"><Default Extension=\"rels\""
                    + " ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default"
                    + " Extension=\"xml\" ContentType=\"application/xml\"/><Override PartName=\"/xl/workbook.xml\""
                    + " ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/></Types>");
            part(zip, "_rels/.rels", relationship("officeDocument", "xl/workbook.xml"));
            part(zip, "xl/workbook.xml", "<workbook xmlns=\"" + MAIN + "\" xmlns:r=\"" + RELATIONSHIPS
                    + "\"><sheets><sheet name=\"secret-sheet\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>");
            part(zip, "xl/_rels/workbook.xml.rels", relationship("worksheet", "worksheets/sheet1.xml"));
            part(zip, "xl/worksheets/sheet1.xml", "<worksheet xmlns=\"" + MAIN + "\">"
                    + ("<x" + namespaces + ">").repeat(230) + "</x>".repeat(230) + "</worksheet>");
        }
        return file.toByteArray();
    }

    private static String relationship(String type, String target) {
        return "<Relationships xmlns=\"" + PACKAGE + "relationships\"><Relationship Id=\"rId1\" Type=\"" + RELATIONSHIPS
                + "/" + type + "\" Target=\"" + target + "\"/></Relationships>";
    }

    private static void part(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
