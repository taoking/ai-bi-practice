package org.aibi.query.result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.aibi.query.result.ReportRows.LevelRows;
import org.aibi.query.result.ReportRows.Row;
import org.junit.jupiter.api.Test;

/** What {@link ReportRows} refuses, so that a number is never taken for one of another group (架构 §2.6.7). */
class ReportRowsTest {

    @Test
    void aRowHasANumberForEachGroupOfItsLevel() {
        LevelRows level = new LevelRows(List.of("a3", "c2"), List.of(new Row(new int[] {2, 1}, new Object[] {5L})));

        assertThat(level.groupKeys()).containsExactly("a3", "c2");
        assertThat(level.rows().getFirst().notUnique()).isFalse();
        for (List<String> groupKeys : List.of(List.<String>of(), List.of("a3"), List.of("a3", "b3", "c2"))) {
            assertThatThrownBy(() -> new LevelRows(groupKeys, level.rows())).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void aRowThatIsNotUniqueHasNoValueThatCouldBeShown() {
        assertThat(new Row(new int[] {1}, new Object[0], true).notUnique()).isTrue();
        assertThatThrownBy(() -> new Row(new int[] {1}, new Object[] {"x"}, true))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
