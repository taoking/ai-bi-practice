package org.aibi.export;

/** Makes a {@link TabularCellStyle} of each cell to import, and counts what it cannot say. */
final class CellStyles {

    private final StyleSheet styles;
    private boolean textEffects;
    private int borderStyles;
    private int fillPatterns;
    private int alignments;
    private int fontSizes;

    CellStyles(StyleSheet styles) {
        this.styles = styles;
    }

    /**
     * @param style   number of the style; its borders are not used
     * @param general alignment if the style has none, {@code null} for that of text
     * @param lines   borders, those of a merged region being around it
     * @param runs    fonts of the parts of the text, {@code null} without
     */
    TabularCellStyle of(int style, TabularAlign general, StyleSheet.Lines lines, RunLooks.Runs runs) {
        SheetColors colors = styles.colors();
        StoredFont font = styles.font(style);
        StyleSheet.Fill fill = styles.fill(style);
        StyleSheet.Alignment alignment = styles.alignment(style);

        textEffects |= font.hasEffects() || styles.isRotated(style)
                || (runs != null && runs.differFrom(RunLooks.Look.of(font, colors)));
        alignments += alignment.isExact() ? 0 : 1;
        countLosses(fill, lines);
        return new TabularCellStyle(TabularCellStyle.DEFAULT_STRING.dataType(), null, null,
                alignment.align() == null ? general : alignment.align(), font.bold(), font.italic(), fontSize(font),
                colors.ofText(font.color()), colors.of(fill.color()), new TabularBorders(border(lines.top()),
                        border(lines.right()), border(lines.bottom()), border(lines.left())));
    }

    /** Of an empty cell that is not imported, as nothing is left of a pattern or a diagonal line. */
    void skip(int style) {
        countLosses(styles.fill(style), styles.lines(style));
    }

    /** The same for a merged region with one cell left; it has no lines around it. */
    void skipRegion(int style) {
        countLosses(styles.fill(style),
                new StyleSheet.Lines(null, null, null, null, styles.lines(style).hasDiagonal()));
    }

    private void countLosses(StyleSheet.Fill fill, StyleSheet.Lines lines) {
        fillPatterns += fill.isExact() ? 0 : 1;
        borderStyles += lines.hasDiagonal() || isChanged(lines.top()) || isChanged(lines.right())
                || isChanged(lines.bottom()) || isChanged(lines.left()) ? 1 : 0;
    }

    private static boolean isChanged(StyleSheet.Line line) {
        return line != null && !line.isExact();
    }

    private TabularBorder border(StyleSheet.Line line) {
        return line == null ? null : new TabularBorder(line.thickness(), styles.colors().of(line.color()));
    }

    /** {@code null} for that of the workbook. */
    private Integer fontSize(StoredFont font) {
        Double size = font.sizePt();
        if (size == null || size.equals(styles.defaultFont().sizePt())) {
            return null;
        }
        int allowed = (int) Math.clamp(Math.round(size), ExcelReader.MIN_FONT_SIZE_PT, ExcelReader.MAX_FONT_SIZE_PT);
        if (allowed != size) {
            fontSizes++;
        }
        return allowed;
    }

    boolean hasTextEffects() {
        return textEffects;
    }

    int borderStyles() {
        return borderStyles;
    }

    int fillPatterns() {
        return fillPatterns;
    }

    int alignments() {
        return alignments;
    }

    int fontSizes() {
        return fontSizes;
    }
}
