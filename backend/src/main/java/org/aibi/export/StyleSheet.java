package org.aibi.export;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.poi.ss.usermodel.BuiltinFormats;
import org.xml.sax.Attributes;

/**
 * The styles of a workbook by the number that cells have. A number without a style, or without a font, fill or border,
 * is the default one, as in POI.
 *
 * <p>Not POI's {@code StylesTable}: it cannot be asked for gradients, keeps two bytes of the number of a format, and
 * finds wrong values only when asked for them. A file can have more than 200,000 styles, so only what is needed of
 * each is kept and nothing is worked out in advance.
 */
final class StyleSheet extends XmlHandler {

    private static final Element STYLES = Element.of("styleSheet",
            Element.of("numFmts", Element.of("numFmt")),
            Element.of("fonts", Element.of("font", StoredFont.elements())),
            Element.of("fills", Element.of("fill",
                    Element.of("patternFill", Element.of("fgColor"), Element.of("bgColor")),
                    Element.of("gradientFill", Element.of("stop", Element.of("color"))))),
            Element.of("borders", Element.of("border", side("left"), side("right"), side("top"), side("bottom"),
                    Element.of("diagonal"))),
            Element.of("cellXfs", Element.of("xf", Element.of("alignment"))),
            Element.of("colors", Element.of("indexedColors", Element.of("rgbColor"))));

    private static Element side(String name) {
        return Element.of(name, Element.of("color"));
    }

    /**
     * Built-in formats that depend on the language of Excel and are not in the file: those of the Chinese one
     * (ECMA-376 part 1, 18.8.30), as only the East Asian ones have any.
     */
    private static final Map<Integer, String> LOCAL_FORMATS = localFormats();

    private static Map<Integer, String> localFormats() {
        String yearMonth = "yyyy\"年\"m\"月\"";
        String monthDay = "m\"月\"d\"日\"";
        String amPmTime = "上午/下午h\"时\"mm\"分\"";
        Map<Integer, String> formats = new HashMap<>();
        for (int id : new int[] {27, 36, 50, 52, 57}) {
            formats.put(id, yearMonth);
        }
        for (int id : new int[] {28, 29, 51, 53, 54, 58}) {
            formats.put(id, monthDay);
        }
        formats.put(30, "m-d-yy");
        formats.put(31, yearMonth + "d\"日\"");
        formats.put(32, "h\"时\"mm\"分\"");
        formats.put(33, "h\"时\"mm\"分\"ss\"秒\"");
        for (int id : new int[] {34, 55}) {
            formats.put(id, amPmTime);
        }
        for (int id : new int[] {35, 56}) {
            formats.put(id, amPmTime + "ss\"秒\"");
        }
        return Map.copyOf(formats);
    }

    /** @param isExact {@code false} if the file has another kind of line, such as a dashed one */
    record Line(TabularBorder.Line thickness, boolean isExact, StoredColor color) {
    }

    /** {@code null} for sides without a line. */
    record Lines(Line top, Line right, Line bottom, Line left, boolean hasDiagonal) {

        static final Lines NONE = new Lines(null, null, null, null, false);

        boolean isEmpty() {
            return top == null && right == null && bottom == null && left == null;
        }
    }

    /**
     * @param color   {@code null} for none
     * @param isExact {@code false} if the file has a pattern or gradient
     */
    record Fill(StoredColor color, boolean isExact) {

        static final Fill NONE = new Fill(null, true);
    }

    /** How the file aligns text; {@link #GENERAL} depends on what is in the cell. */
    enum Alignment {
        GENERAL(null, true),
        LEFT(TabularAlign.LEFT, true),
        CENTER(TabularAlign.CENTER, true),
        RIGHT(TabularAlign.RIGHT, true),
        JUSTIFY(TabularAlign.LEFT, false),
        FILL(TabularAlign.LEFT, false),
        DISTRIBUTED(TabularAlign.CENTER, false),
        CENTER_CONTINUOUS(TabularAlign.CENTER, false);

        private final TabularAlign align;
        private final boolean isExact;

        Alignment(TabularAlign align, boolean isExact) {
            this.align = align;
            this.isExact = isExact;
        }

        /** {@code null} for {@link #GENERAL}. */
        TabularAlign align() {
            return align;
        }

        boolean isExact() {
            return isExact;
        }

        private static Alignment read(String name) {
            return switch (name) {
                case null -> GENERAL;
                case "general" -> GENERAL;
                case "left" -> LEFT;
                case "center" -> CENTER;
                case "right" -> RIGHT;
                case "justify" -> JUSTIFY;
                case "fill" -> FILL;
                case "distributed" -> DISTRIBUTED;
                case "centerContinuous" -> CENTER_CONTINUOUS;
                default -> throw SheetUnreadableException.corrupted();
            };
        }
    }

    /** Of a cell that the file does not have. */
    static final int NO_STYLE = -1;

    /** A style, with the numbers of its parts. */
    private record Style(int format, int font, int fill, int border, Alignment alignment, boolean isRotated) {

        static final Style DEFAULT = new Style(0, 0, 0, 0, Alignment.GENERAL, false);
    }

    private final Map<Integer, String> formats = new HashMap<>();
    private final List<StoredFont> fonts = new ArrayList<>();
    private final List<Fill> fills = new ArrayList<>();
    private final List<Lines> borders = new ArrayList<>();
    private final List<Style> styles = new ArrayList<>();
    private final List<Integer> palette = new ArrayList<>();
    private final SheetColors colors;

    // what is being read
    private String section;
    private StoredFont font;
    private Fill fill;
    private String pattern;
    private Lines lines;
    private String side;
    private String sideStyle;
    private StoredColor color;

    private StyleSheet(InputStream styles, InputStream theme, Deadline deadline) {
        super(MAIN_NAMESPACE, STYLES, deadline);
        if (styles != null) {
            parse(styles);
        }
        this.colors = new SheetColors(SheetColors.readTheme(theme, deadline), palette);
    }

    /** @param styles, theme {@code null} if the file has none */
    static StyleSheet read(InputStream styles, InputStream theme, Deadline deadline) {
        return new StyleSheet(styles, theme, deadline);
    }

    // ---- looking up -------------------------------------------------------------------------------

    SheetColors colors() {
        return colors;
    }

    /** Whether an empty cell with the style can be seen: it has a background or borders. */
    boolean isVisible(int style) {
        return fill(style).color != null || !lines(style).isEmpty();
    }

    StoredFont font(int style) {
        return at(fonts, at(styles, style, Style.DEFAULT).font, StoredFont.DEFAULT);
    }

    /** The font of cells without a style of their own. */
    StoredFont defaultFont() {
        return at(fonts, 0, StoredFont.DEFAULT);
    }

    Fill fill(int style) {
        return at(fills, at(styles, style, Style.DEFAULT).fill, Fill.NONE);
    }

    Lines lines(int style) {
        return at(borders, at(styles, style, Style.DEFAULT).border, Lines.NONE);
    }

    Alignment alignment(int style) {
        return at(styles, style, Style.DEFAULT).alignment;
    }

    boolean isRotated(int style) {
        return at(styles, style, Style.DEFAULT).isRotated;
    }

    /** {@code null} if the number of the format is unknown. */
    String format(int style) {
        int id = at(styles, style, Style.DEFAULT).format;
        String own = formats.get(id);
        if (own != null) {
            return own;
        }
        String local = LOCAL_FORMATS.get(id);
        if (local != null) {
            return local;
        }
        return switch (id) {
            case 14 -> ShownText.SHORT_DATE;
            case 22 -> ShownText.SHORT_DATE_TIME;
            // POI has made up names for these
            case 23, 24, 25, 26 -> null;
            default -> BuiltinFormats.getBuiltinFormat(id);
        };
    }

    private static <T> T at(List<T> list, int index, T defaultValue) {
        return index >= 0 && index < list.size() ? list.get(index) : defaultValue;
    }

    // ---- reading ----------------------------------------------------------------------------------

    @Override
    void open(String name, Attributes attributes) {
        switch (name) {
            case "numFmts", "fonts", "fills", "borders", "cellXfs", "colors" -> section = name;
            case "numFmt" -> readFormat(attributes);
            case "xf" -> styles.add(new Style(number(attributes, "numFmtId"), number(attributes, "fontId"),
                    number(attributes, "fillId"), number(attributes, "borderId"), Alignment.GENERAL, false));
            case "alignment" -> {
                Style style = styles.removeLast();
                styles.add(new Style(style.format, style.font, style.fill, style.border,
                        Alignment.read(attributes.getValue("horizontal")), number(attributes, "textRotation") != 0));
            }
            case "rgbColor" -> {
                if (palette.size() < StoredColor.PALETTE_SIZE) {
                    palette.add(StoredColor.parseRgb(attributes.getValue("rgb")));
                }
            }
            default -> {
                if (section != null) {
                    openPart(name, attributes);
                }
            }
        }
    }

    private void openPart(String name, Attributes attributes) {
        switch (section) {
            case "fonts" -> font = name.equals("font") ? StoredFont.DEFAULT : font.with(name, attributes);
            case "fills" -> openFill(name, attributes);
            case "borders" -> openBorder(name, attributes);
            default -> { }
        }
    }

    private void readFormat(Attributes attributes) {
        String code = attributes.getValue("formatCode");
        if (code == null) {
            throw SheetUnreadableException.corrupted();
        }
        formats.put(parseNumber(attributes.getValue("numFmtId")), code);
    }

    private void openFill(String name, Attributes attributes) {
        switch (name) {
            case "fill" -> fill = Fill.NONE;
            case "patternFill" -> {
                pattern = attributes.getValue("patternType");
                fill = switch (pattern) {
                    case null -> Fill.NONE;
                    case "none" -> Fill.NONE;
                    // black, unless it says otherwise
                    case "solid" -> new Fill(new StoredColor(StoredColor.Kind.RGB, 0, 0), true);
                    default -> new Fill(null, false);
                };
            }
            case "fgColor" -> {
                StoredColor foreground = StoredColor.read(attributes);
                if ("solid".equals(pattern) && !foreground.isAutomatic()) {
                    fill = new Fill(foreground, true);
                }
            }
            case "bgColor" -> {
                StoredColor background = StoredColor.read(attributes);
                boolean isNone = background.isAutomatic() || (background.kind() == StoredColor.Kind.INDEXED
                        && background.value() == StoredColor.SYSTEM_BACKGROUND);
                if (!fill.isExact && !isNone) {
                    fill = new Fill(background, false);
                }
            }
            case "gradientFill" -> fill = new Fill(null, false);
            case "color" -> {
                StoredColor stop = StoredColor.read(attributes);
                if (fill.color == null && !stop.isAutomatic()) {
                    fill = new Fill(stop, false);
                }
            }
            default -> { }
        }
    }

    private void openBorder(String name, Attributes attributes) {
        switch (name) {
            case "border" -> lines = new Lines(null, null, null, null,
                    isTrue(attributes.getValue("diagonalUp")) || isTrue(attributes.getValue("diagonalDown")));
            case "color" -> color = StoredColor.read(attributes);
            case "diagonal" -> {
                if (thickness(attributes.getValue("style")) == null) {
                    lines = new Lines(lines.top, lines.right, lines.bottom, lines.left, false);
                }
            }
            default -> {
                side = name;
                sideStyle = attributes.getValue("style");
                color = null;
            }
        }
    }

    @Override
    void close(String name) {
        switch (name) {
            case "font" -> fonts.add(font);
            case "fill" -> fills.add(fill);
            case "border" -> borders.add(lines);
            case "left", "right", "top", "bottom" -> closeSide();
            default -> { }
        }
    }

    private void closeSide() {
        TabularBorder.Line thickness = thickness(sideStyle);
        if (thickness == null) {
            return;
        }
        boolean isExact = switch (sideStyle) {
            case "thin", "medium", "thick" -> true;
            default -> false;
        };
        Line line = new Line(thickness, isExact, color);
        lines = new Lines(side.equals("top") ? line : lines.top, side.equals("right") ? line : lines.right,
                side.equals("bottom") ? line : lines.bottom, side.equals("left") ? line : lines.left,
                lines.hasDiagonal);
    }

    /** {@code null} for no line. */
    private static TabularBorder.Line thickness(String style) {
        return switch (style) {
            case null -> null;
            case "none" -> null;
            case "thin", "hair", "dotted", "dashed", "dashDot", "dashDotDot" -> TabularBorder.Line.THIN;
            case "medium", "mediumDashed", "mediumDashDot", "mediumDashDotDot", "slantDashDot" ->
                    TabularBorder.Line.MEDIUM;
            case "thick", "double" -> TabularBorder.Line.THICK;
            default -> throw SheetUnreadableException.corrupted();
        };
    }

    /** 0 without the attribute. */
    private static int number(Attributes attributes, String name) {
        String value = attributes.getValue(name);
        return value == null ? 0 : parseNumber(value);
    }
}
