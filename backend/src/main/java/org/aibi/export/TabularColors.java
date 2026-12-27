package org.aibi.export;

import java.util.Locale;
import java.util.regex.Pattern;

/** Checks and normalizes {@code #RRGGBB} colors of the input model (架构 §2.16.3). */
final class TabularColors {

    private static final Pattern RGB = Pattern.compile("#[0-9A-Fa-f]{6}");

    private TabularColors() {
    }

    /** Upper case, so that two spellings of a color share one Excel style; {@code null} stays {@code null}. */
    static String normalize(String color, String name) {
        if (color == null) {
            return null;
        }
        if (!RGB.matcher(color).matches()) {
            throw new IllegalArgumentException(name + " must be #RRGGBB");
        }
        return color.toUpperCase(Locale.ROOT);
    }
}
