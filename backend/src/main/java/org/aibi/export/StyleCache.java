package org.aibi.export;

import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.DataFormat;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.xssf.model.StylesTable;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.extensions.XSSFCellBorder;
import org.apache.poi.xssf.usermodel.extensions.XSSFCellBorder.BorderSide;
import org.apache.poi.xssf.usermodel.extensions.XSSFCellFill;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.STPatternType;

/**
 * Creates each combination of cell formatting once per workbook, so the number of styles does not grow with the
 * number of cells and stays below Excel's limit of 64,000 (架构 §2.16.2, §2.16.3).
 */
final class StyleCache {

    static final String GENERAL_FORMAT = "General";
    /** Size of the workbook's default font, Calibri 11. */
    static final int DEFAULT_FONT_SIZE_PT = 11;

    /**
     * The formatting of a cell that does not depend on its value.
     *
     * @param font {@code null} for the default font
     * @param wrap wrap lines, starting at the top of the cell
     */
    record Look(HorizontalAlignment alignment, FontKey font, String backgroundColor, TabularBorders borders,
            boolean wrap) {

        static Look of(TabularCellStyle style, TabularBorders borders) {
            return new Look(toPoiAlignment(style.effectiveAlign()), FontKey.of(style), style.backgroundColor(),
                    borders, false);
        }

        private static HorizontalAlignment toPoiAlignment(TabularAlign align) {
            return switch (align) {
                case LEFT -> HorizontalAlignment.LEFT;
                case CENTER -> HorizontalAlignment.CENTER;
                case RIGHT -> HorizontalAlignment.RIGHT;
            };
        }
    }

    record FontKey(boolean bold, boolean italic, int sizePt, String color) {

        /** {@code null} when the style sets nothing about the font. */
        static FontKey of(TabularCellStyle style) {
            if (!style.bold() && !style.italic() && style.fontSizePt() == null && style.color() == null) {
                return null;
            }
            return new FontKey(style.bold(), style.italic(),
                    style.fontSizePt() == null ? DEFAULT_FONT_SIZE_PT : style.fontSizePt(), style.color());
        }
    }

    private record StyleKey(String dataFormat, boolean quotePrefix, Look look) {
    }

    private final SXSSFWorkbook workbook;
    private final StylesTable stylesTable;
    private final DataFormat dataFormat;
    private final Map<StyleKey, CellStyle> styles = new HashMap<>();
    private final Map<String, Short> formats = new HashMap<>();
    private final Map<FontKey, XSSFFont> fonts = new HashMap<>();
    private final Map<String, Integer> fillIds = new HashMap<>();
    private final Map<TabularBorders, Integer> borderIds = new HashMap<>();

    StyleCache(SXSSFWorkbook workbook) {
        this.workbook = workbook;
        this.stylesTable = workbook.getXSSFWorkbook().getStylesSource();
        this.dataFormat = workbook.createDataFormat();
    }

    CellStyle get(String formatString, Look look, boolean quotePrefix) {
        return styles.computeIfAbsent(new StyleKey(formatString, quotePrefix, look), this::createStyle);
    }

    private CellStyle createStyle(StyleKey key) {
        XSSFCellStyle style = (XSSFCellStyle) workbook.createCellStyle();
        Look look = key.look();
        style.setAlignment(look.alignment());
        if (!GENERAL_FORMAT.equals(key.dataFormat())) {
            style.setDataFormat(formats.computeIfAbsent(key.dataFormat(), dataFormat::getFormat));
        }
        if (key.quotePrefix()) {
            style.setQuotePrefixed(true);
        }
        if (look.wrap()) {
            style.setWrapText(true);
            style.setVerticalAlignment(VerticalAlignment.TOP);
        }
        if (look.font() != null) {
            style.setFont(fonts.computeIfAbsent(look.font(), this::createFont));
        }
        if (look.backgroundColor() != null) {
            style.getCoreXf().setFillId(fillIds.computeIfAbsent(look.backgroundColor(), this::createFill));
            style.getCoreXf().setApplyFill(true);
        }
        if (look.borders() != null) {
            style.getCoreXf().setBorderId(borderIds.computeIfAbsent(look.borders(), this::createBorders));
            style.getCoreXf().setApplyBorder(true);
        }
        return style;
    }

    private XSSFFont createFont(FontKey key) {
        XSSFFont font = (XSSFFont) workbook.createFont();
        font.setBold(key.bold());
        font.setItalic(key.italic());
        font.setFontHeightInPoints((short) key.sizePt());
        if (key.color() != null) {
            font.setColor(color(key.color()));
        }
        return font;
    }

    /*
     * Fills and borders are completed first and registered once. The setters of XSSFCellStyle register every step in
     * between as well, and compare each with all registered before: seconds for 2,000 combinations.
     */

    private int createFill(String backgroundColor) {
        XSSFCellFill fill = new XSSFCellFill();
        fill.setPatternType(STPatternType.SOLID);
        fill.setFillForegroundColor(color(backgroundColor));
        return stylesTable.putFill(fill);
    }

    private int createBorders(TabularBorders borders) {
        XSSFCellBorder border = new XSSFCellBorder();
        setLine(border, BorderSide.LEFT, borders.left());
        setLine(border, BorderSide.RIGHT, borders.right());
        setLine(border, BorderSide.TOP, borders.top());
        setLine(border, BorderSide.BOTTOM, borders.bottom());
        return stylesTable.putBorder(border);
    }

    private static void setLine(XSSFCellBorder border, BorderSide side, TabularBorder line) {
        if (line != null) {
            border.setBorderStyle(side, lineStyle(line));
            border.setBorderColor(side, color(line.color()));
        }
    }

    private static BorderStyle lineStyle(TabularBorder border) {
        return switch (border.line()) {
            case THIN -> BorderStyle.THIN;
            case MEDIUM -> BorderStyle.MEDIUM;
            case THICK -> BorderStyle.THICK;
        };
    }

    /** With an opaque alpha byte: the file format wants ARGB. */
    private static XSSFColor color(String rgb) {
        return new XSSFColor(HexFormat.of().parseHex("FF" + rgb.substring(1)), null);
    }
}
