package org.aibi.export;

import java.util.Objects;

import org.xml.sax.Attributes;

/**
 * Compares the fonts of the runs, i.e. parts, of a text. Only one font can be imported for all of it, that of the
 * cell. Keeps one of the fonts, however many runs there are.
 */
final class RunLooks {

    /** What can be seen of a font; its name is not imported. */
    record Look(boolean bold, boolean italic, Double sizePt, String color) {

        static Look of(StoredFont font, SheetColors colors) {
            // the default color is black, too
            return new Look(font.bold(), font.italic(), font.sizePt(),
                    Objects.requireNonNullElse(colors.ofText(font.color()), "#000000"));
        }

        boolean isSameAs(Look other) {
            return bold == other.bold && italic == other.italic && Objects.equals(color, other.color)
                    && (sizePt == null || other.sizePt == null || sizePt.equals(other.sizePt));
        }
    }

    /**
     * @param look        of the first run that has a font
     * @param isDifferent whether another run has another look, or any has effects
     */
    record Runs(Look look, boolean isDifferent) {

        boolean differFrom(Look cell) {
            return isDifferent || !look.isSameAs(cell);
        }
    }

    private final SheetColors colors;
    private Runs runs;
    /** Of the current run, {@code null} for that of the cell. */
    private StoredFont font;
    private boolean hasText;

    RunLooks(SheetColors colors) {
        this.colors = colors;
    }

    static XmlHandler.Element properties() {
        return XmlHandler.Element.of("rPr", StoredFont.elements());
    }

    /** An element starts, of a run or in {@link #properties}. */
    void open(String name, Attributes attributes) {
        if (name.equals("rPr")) {
            font = StoredFont.DEFAULT;
        } else if (font != null) {
            font = font.with(name, attributes);
        }
    }

    /** The current run has text. */
    void text() {
        hasText = true;
    }

    void closeRun() {
        if (font != null && hasText) {
            Look look = Look.of(font, colors);
            runs = runs == null ? new Runs(look, font.hasEffects())
                    : new Runs(runs.look, runs.isDifferent || font.hasEffects() || !look.isSameAs(runs.look));
        }
        font = null;
        hasText = false;
    }

    /** {@code null} if no run has a font; starts over. */
    Runs take() {
        Runs taken = runs;
        runs = null;
        hasText = false;
        return taken;
    }
}
