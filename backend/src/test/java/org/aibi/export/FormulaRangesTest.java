package org.aibi.export;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

class FormulaRangesTest {

    @Test
    void findsTheSameAsLookingAtEachRange() {
        Random random = new Random(675);
        for (int i = 0; i < 300; i++) {
            // small, so that ranges overlap; at both ends of the columns
            int offset = i % 2 == 0 ? 0 : TabularSheet.MAX_EXCEL_COLUMNS - 12;
            List<CellRange> ranges = new ArrayList<>();
            for (int count = random.nextInt(8); count > 0; count--) {
                int row = 1 + random.nextInt(12);
                int column = 1 + random.nextInt(12);
                ranges.add(new CellRange(row, row + random.nextInt(13 - row), offset + column,
                        offset + column + random.nextInt(13 - column)));
            }
            FormulaRanges formulas = new FormulaRanges(ranges);
            for (int row = 1; row <= 12; row++) {
                for (int column = offset + 1; column <= offset + 12; column++) {
                    assertThat(formulas.contain(row, column)).as("%d,%d in %s", row, column, ranges)
                            .isEqualTo(isInAny(ranges, row, column));
                }
            }
        }
    }

    private static boolean isInAny(List<CellRange> ranges, int row, int column) {
        return ranges.stream().anyMatch(range -> range.firstRow() <= row && row <= range.lastRow()
                && range.firstColumn() <= column && column <= range.lastColumn());
    }
}
