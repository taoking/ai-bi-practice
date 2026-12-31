package org.aibi.export;

import java.io.InputStream;
import java.util.HexFormat;
import java.util.List;

import org.xml.sax.Attributes;

/** The theme and palette of a workbook, and with them the colors of its cells as {@code #RRGGBB} (ADR-009). */
final class SheetColors {

    /** Names of the theme colors in the order cells number them, which is not that of the theme. */
    private static final List<String> THEME_NAMES = List.of("lt1", "dk1", "lt2", "dk2", "accent1", "accent2", "accent3",
            "accent4", "accent5", "accent6", "hlink", "folHlink");
    private static final int THEME_TEXT = 1;
    /** Office 2013 to 2022, for files without a theme. */
    private static final int[] DEFAULT_THEME = {0xFFFFFF, 0x000000, 0xE7E6E6, 0x44546A, 0x4472C4, 0xED7D31, 0xA5A5A5,
            0xFFC000, 0x5B9BD5, 0x70AD47, 0x0563C1, 0x954F72};

    /** The first eight are there twice. Not from POI, which has no 0 to 7 and another color for 25. */
    private static final int[] DEFAULT_PALETTE = {
            0x000000, 0xFFFFFF, 0xFF0000, 0x00FF00, 0x0000FF, 0xFFFF00, 0xFF00FF, 0x00FFFF,
            0x000000, 0xFFFFFF, 0xFF0000, 0x00FF00, 0x0000FF, 0xFFFF00, 0xFF00FF, 0x00FFFF,
            0x800000, 0x008000, 0x000080, 0x808000, 0x800080, 0x008080, 0xC0C0C0, 0x808080,
            0x9999FF, 0x993366, 0xFFFFCC, 0xCCFFFF, 0x660066, 0xFF8080, 0x0066CC, 0xCCCCFF,
            0x000080, 0xFF00FF, 0xFFFF00, 0x00FFFF, 0x800080, 0x800000, 0x008080, 0x0000FF,
            0x00CCFF, 0xCCFFFF, 0xCCFFCC, 0xFFFF99, 0x99CCFF, 0xFF99CC, 0xCC99FF, 0xFFCC99,
            0x3366FF, 0x33CCCC, 0x99CC00, 0xFFCC00, 0xFF9900, 0xFF6600, 0x666699, 0x969696,
            0x003366, 0x339966, 0x003300, 0x333300, 0x993300, 0x993366, 0x333399, 0x333333};

    private static final HexFormat HEX = HexFormat.of().withUpperCase();

    private final int[] theme;
    private final int[] palette;

    /** @param palette the first colors of the palette, if the workbook has its own */
    SheetColors(int[] theme, List<Integer> palette) {
        this.theme = theme;
        this.palette = DEFAULT_PALETTE.clone();
        for (int i = 0; i < palette.size(); i++) {
            this.palette[i] = palette.get(i);
        }
    }

    /** {@code #RRGGBB}, {@code null} if automatic. */
    String of(StoredColor color) {
        if (color == null || color.isAutomatic()) {
            return null;
        }
        int rgb = switch (color.kind()) {
            case AUTOMATIC, RGB -> color.value();
            case THEME -> theme[color.value()];
            case INDEXED -> color.value() == StoredColor.SYSTEM_BACKGROUND ? 0xFFFFFF : palette[color.value()];
        };
        return "#" + HEX.toHexDigits(withTint(rgb, color.tint()), 6);
    }

    /** As {@link #of}, and {@code null} for the black that text has anyway. */
    String ofText(StoredColor color) {
        String rgb = of(color);
        boolean isDefault = color != null && color.kind() == StoredColor.Kind.THEME && color.value() == THEME_TEXT
                && color.tint() == 0 && "#000000".equals(rgb);
        return isDefault ? null : rgb;
    }

    /**
     * Changes the lightness and keeps hue and saturation. {@code XSSFColor.getRGBWithTint()} of POI changes each of
     * red, green and blue instead, which is up to 41 off.
     */
    private static int withTint(int rgb, double tint) {
        if (tint == 0) {
            return rgb;
        }
        double red = (rgb >> 16 & 0xFF) / 255.0;
        double green = (rgb >> 8 & 0xFF) / 255.0;
        double blue = (rgb & 0xFF) / 255.0;
        double max = Math.max(red, Math.max(green, blue));
        double min = Math.min(red, Math.min(green, blue));
        double range = max - min;
        double lightness = (max + min) / 2;
        double saturation = range == 0 ? 0 : range / (1 - Math.abs(2 * lightness - 1));

        double changed = tint < 0 ? lightness * (1 + tint) : lightness * (1 - tint) + tint;
        double changedRange = saturation * (1 - Math.abs(2 * changed - 1));
        // each channel stays at the same place between the smallest and the greatest, which is what keeps the hue
        double scale = range == 0 ? 0 : changedRange / range;
        double low = changed - changedRange / 2;
        return channel(low + (red - min) * scale) << 16 | channel(low + (green - min) * scale) << 8
                | channel(low + (blue - min) * scale);
    }

    private static int channel(double value) {
        return (int) Math.round(Math.clamp(value, 0, 1) * 255);
    }

    /** @param in {@code null} if the workbook has no theme */
    static int[] readTheme(InputStream in, Deadline deadline) {
        ThemeHandler handler = new ThemeHandler(deadline);
        if (in != null) {
            handler.parse(in);
        }
        return handler.colors;
    }

    private static final class ThemeHandler extends XmlHandler {
        private static final Element THEME = Element.of("theme", Element.of("themeElements", Element.of("clrScheme",
                THEME_NAMES.stream().map(name -> Element.of(name, Element.of("srgbClr"), Element.of("sysClr")))
                        .toArray(Element[]::new))));

        private final int[] colors = DEFAULT_THEME.clone();
        private int current;

        ThemeHandler(Deadline deadline) {
            super("http://schemas.openxmlformats.org/drawingml/2006/main", THEME, deadline);
        }

        @Override
        void open(String name, Attributes attributes) {
            switch (name) {
                case "srgbClr" -> colors[current] = StoredColor.parseRgb(attributes.getValue("val"));
                case "sysClr" -> {
                    // the color it had when the file was saved
                    String last = attributes.getValue("lastClr");
                    if (last != null) {
                        colors[current] = StoredColor.parseRgb(last);
                    }
                }
                default -> current = Math.max(0, THEME_NAMES.indexOf(name));
            }
        }
    }
}
