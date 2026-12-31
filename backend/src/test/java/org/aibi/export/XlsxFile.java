package org.aibi.export;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Writes {@code .xlsx} files part by part, so that each part can be broken. Starts as a valid, empty workbook. */
final class XlsxFile {

    static final String MAIN = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    static final String RELATIONSHIPS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    static final String PACKAGE = "http://schemas.openxmlformats.org/package/2006/";
    static final String WORKBOOK_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml";

    static final String CONTENT_TYPES = "[Content_Types].xml";
    static final String PACKAGE_RELATIONSHIPS = "_rels/.rels";
    static final String WORKBOOK = "xl/workbook.xml";
    static final String WORKBOOK_RELATIONSHIPS = "xl/_rels/workbook.xml.rels";
    static final String SHEET = "xl/worksheets/sheet1.xml";
    static final String STRINGS = "xl/sharedStrings.xml";
    static final String STYLES = "xl/styles.xml";
    static final String THEME = "xl/theme/theme1.xml";

    /** Writes a part of any size without holding it in memory. */
    interface Content {
        void writeTo(OutputStream out) throws IOException;
    }

    private record Part(String name, Content content) {
    }

    private final List<Part> parts = new ArrayList<>();

    XlsxFile() {
        part(CONTENT_TYPES, contentTypes(WORKBOOK_TYPE));
        part(PACKAGE_RELATIONSHIPS, relationships(Map.of("rId1", "officeDocument xl/workbook.xml")));
        part(WORKBOOK, workbook("<sheet name=\"Data\" sheetId=\"1\" r:id=\"rId1\"/>"));
        Map<String, String> related = new LinkedHashMap<>();
        related.put("rId1", "worksheet worksheets/sheet1.xml");
        related.put("rId2", "styles styles.xml");
        related.put("rId3", "theme theme/theme1.xml");
        related.put("rId4", "sharedStrings sharedStrings.xml");
        part(WORKBOOK_RELATIONSHIPS, relationships(related));
        part(SHEET, worksheet(""));
        part(STYLES, "<styleSheet xmlns=\"" + MAIN + "\"/>");
        part(THEME, "<a:theme xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" name=\"Office\"/>");
        part(STRINGS, strings());
    }

    /** @param rows content of {@code sheetData} */
    static XlsxFile ofRows(String rows) {
        return new XlsxFile().part(SHEET, worksheet("<sheetData>" + rows + "</sheetData>"));
    }

    /** @param content everything inside {@code worksheet} */
    static XlsxFile ofSheet(String content) {
        return new XlsxFile().part(SHEET, worksheet(content));
    }

    // ---- parts ------------------------------------------------------------------------------------

    static String contentTypes(String workbookType) {
        return "<Types xmlns=\"" + PACKAGE + "content-types\">"
                + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                + "<Override PartName=\"/xl/workbook.xml\" ContentType=\"" + workbookType + "\"/></Types>";
    }

    /** @param related type and target by ID */
    static String relationships(Map<String, String> related) {
        StringBuilder xml = new StringBuilder("<Relationships xmlns=\"" + PACKAGE + "relationships\">");
        related.forEach((id, typeAndTarget) -> xml.append("<Relationship Id=\"").append(id).append("\" Type=\"")
                .append(RELATIONSHIPS).append('/').append(typeAndTarget.replaceFirst(" ", "\" Target=\"")).append("\"/>"));
        return xml.append("</Relationships>").toString();
    }

    static String workbook(String sheets) {
        return "<workbook xmlns=\"" + MAIN + "\" xmlns:r=\"" + RELATIONSHIPS + "\"><sheets>" + sheets
                + "</sheets></workbook>";
    }

    static String worksheet(String content) {
        return "<worksheet xmlns=\"" + MAIN + "\">" + content + "</worksheet>";
    }

    static String strings(String... strings) {
        StringBuilder xml = new StringBuilder("<sst xmlns=\"" + MAIN + "\">");
        for (String string : strings) {
            xml.append("<si><t>").append(string).append("</t></si>");
        }
        return xml.append("</sst>").toString();
    }

    /** @param content everything inside {@code styleSheet} */
    static String styles(String content) {
        return "<styleSheet xmlns=\"" + MAIN + "\">" + content + "</styleSheet>";
    }

    /** Styles 1, 2 and so on have these number formats. */
    static String formats(String... codes) {
        StringBuilder formats = new StringBuilder();
        StringBuilder styles = new StringBuilder("<xf/>");
        for (int i = 0; i < codes.length; i++) {
            formats.append("<numFmt numFmtId=\"").append(200 + i).append("\" formatCode='")
                    .append(codes[i].replace("&", "&amp;").replace("<", "&lt;").replace("'", "&apos;")).append("'/>");
            styles.append("<xf numFmtId=\"").append(200 + i).append("\"/>");
        }
        return styles("<numFmts>" + formats + "</numFmts><cellXfs>" + styles + "</cellXfs>");
    }

    /** A number with a style. */
    static String number(String ref, int style, String value) {
        return "<c r=\"" + ref + "\" s=\"" + style + "\"><v>" + value + "</v></c>";
    }

    /** A cell with text in it. */
    static String text(String ref, String text) {
        return "<c r=\"" + ref + "\" t=\"inlineStr\"><is><t>" + text + "</t></is></c>";
    }

    static String merges(String... refs) {
        StringBuilder xml = new StringBuilder("<mergeCells>");
        for (String ref : refs) {
            xml.append("<mergeCell ref=\"").append(ref).append("\"/>");
        }
        return xml.append("</mergeCells>").toString();
    }

    // ---- file -------------------------------------------------------------------------------------

    /** Replaces the part of that name or adds one at the end. */
    XlsxFile part(String name, String content) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        return part(name, out -> out.write(bytes));
    }

    XlsxFile part(String name, Content content) {
        Part part = new Part(name, content);
        for (int i = 0; i < parts.size(); i++) {
            if (parts.get(i).name.equals(name)) {
                parts.set(i, part);
                return this;
            }
        }
        parts.add(part);
        return this;
    }

    XlsxFile without(String name) {
        parts.removeIf(part -> part.name.equals(name));
        return this;
    }

    int partCount() {
        return parts.size();
    }

    byte[] build() {
        return build(Deflater.DEFAULT_COMPRESSION);
    }

    /** With parts that can be read and changed in the file. */
    byte[] buildUncompressed() {
        return build(Deflater.NO_COMPRESSION);
    }

    private byte[] build(int level) {
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(file)) {
            zip.setLevel(level);
            for (Part part : parts) {
                zip.putNextEntry(new ZipEntry(part.name));
                part.content.writeTo(zip);
                zip.closeEntry();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return file.toByteArray();
    }
}
