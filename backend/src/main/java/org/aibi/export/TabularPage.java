package org.aibi.export;

import java.util.Objects;

/**
 * Print setup of a {@link TabularSheet} (架构 §2.16.3). The width always shrinks to one page, and the page number is
 * always in the footer.
 *
 * @param topMm          margins in millimeters, greater than 0
 * @param firstHeaderRow first 1-based body row repeated on every page, {@code null} (with {@code lastHeaderRow}) for
 *                       none
 * @param lastHeaderRow  last repeated row, inclusive
 * @param gridLines      print grid lines; cells with a background then get thin borders, because Excel does not print
 *                       grid lines on them
 */
public record TabularPage(
        Paper paper,
        boolean landscape,
        int topMm,
        int rightMm,
        int bottomMm,
        int leftMm,
        Integer firstHeaderRow,
        Integer lastHeaderRow,
        boolean gridLines) {

    public enum Paper { A3, A4, A5, LETTER }

    public TabularPage {
        Objects.requireNonNull(paper, "paper");
        if (topMm <= 0 || rightMm <= 0 || bottomMm <= 0 || leftMm <= 0) {
            throw new IllegalArgumentException("page margins must be positive");
        }
        if ((firstHeaderRow == null) != (lastHeaderRow == null)) {
            throw new IllegalArgumentException("firstHeaderRow and lastHeaderRow must be given together");
        }
        if (firstHeaderRow != null && (firstHeaderRow < 1 || lastHeaderRow < firstHeaderRow)) {
            throw new IllegalArgumentException("header rows must satisfy 1 <= firstHeaderRow <= lastHeaderRow");
        }
    }
}
