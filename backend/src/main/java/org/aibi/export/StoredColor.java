package org.aibi.export;

import org.xml.sax.Attributes;

/**
 * A color as a file has it. What it looks like depends on the theme and the palette, see {@link SheetColors}.
 *
 * @param value {@code 0xRRGGBB}, or a number in the theme or palette; not used for {@link Kind#AUTOMATIC}
 * @param tint  darker from -1, brighter up to 1
 */
record StoredColor(Kind kind, int value, double tint) {

    enum Kind { AUTOMATIC, RGB, THEME, INDEXED }

    static final int THEME_SIZE = 12;
    static final int PALETTE_SIZE = 64;
    /** The first number after the palette is the text color of the system, i.e. automatic, the next one this. */
    static final int SYSTEM_BACKGROUND = 65;

    private static final StoredColor AUTOMATIC = new StoredColor(Kind.AUTOMATIC, 0, 0);

    /** Numbers that do not exist are automatic. */
    static StoredColor read(Attributes attributes) {
        Double tint = XmlHandler.parseMeasure(attributes.getValue("tint"));
        double limited = tint == null ? 0 : Math.clamp(tint, -1, 1);
        String theme = attributes.getValue("theme");
        if (theme != null) {
            int number = XmlHandler.parseNumber(theme);
            return number < THEME_SIZE ? new StoredColor(Kind.THEME, number, limited) : AUTOMATIC;
        }
        String rgb = attributes.getValue("rgb");
        if (rgb != null) {
            return new StoredColor(Kind.RGB, parseRgb(rgb), limited);
        }
        String indexed = attributes.getValue("indexed");
        if (indexed != null) {
            int number = XmlHandler.parseNumber(indexed);
            if (number < PALETTE_SIZE || number == SYSTEM_BACKGROUND) {
                return new StoredColor(Kind.INDEXED, number, limited);
            }
        }
        return AUTOMATIC;
    }

    /** With or without the alpha byte in front, which Excel ignores. */
    static int parseRgb(String hex) {
        if (hex == null || !hex.matches("([0-9A-Fa-f]{2})?[0-9A-Fa-f]{6}")) {
            throw SheetUnreadableException.corrupted();
        }
        return Integer.parseInt(hex.substring(hex.length() - 6), 16);
    }

    boolean isAutomatic() {
        return kind == Kind.AUTOMATIC;
    }
}
