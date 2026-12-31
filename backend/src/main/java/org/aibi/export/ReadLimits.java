package org.aibi.export;

import java.time.Duration;

/**
 * What {@link ExcelReader} may import at most; the caller sets these from what it can store. Reaching one is allowed,
 * exceeding it ends the reading (架构 §2.16.4). Limits of the file itself are in
 * {@link XlsxEntries}, that of number formats in {@link SheetCells}.
 *
 * @param rows               rows without the hidden ones
 * @param columns            columns without the hidden ones
 * @param cells              imported cells; a merged region is one
 * @param merges             merged regions, except those that are hidden completely
 * @param cellTextCodePoints text of one cell in Unicode code points
 * @param totalTextLength    text of all imported cells in UTF-16 code units
 * @param timeout            for the whole reading
 */
public record ReadLimits(int rows, int columns, int cells, int merges, int cellTextCodePoints, int totalTextLength,
        Duration timeout) {

    public ReadLimits {
        if (rows < 1 || columns < 1 || cells < 1 || merges < 1 || cellTextCodePoints < 1 || totalTextLength < 1) {
            throw new IllegalArgumentException("limits must be positive");
        }
        if (!timeout.isPositive()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
    }
}
