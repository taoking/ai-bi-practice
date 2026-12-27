package org.aibi.export;

import java.util.Objects;

/**
 * One solid border line (架构 §2.16.3).
 *
 * @param line  thickness, declared from thin to thick
 * @param color {@code #RRGGBB}, stored in upper case; {@code null} means black
 */
public record TabularBorder(Line line, String color) {

    /** Thickness; the order of the constants decides which of two lines on one edge wins. */
    public enum Line { THIN, MEDIUM, THICK }

    private static final String BLACK = "#000000";

    public TabularBorder {
        Objects.requireNonNull(line, "line");
        color = color == null ? BLACK : TabularColors.normalize(color, "border color");
    }
}
