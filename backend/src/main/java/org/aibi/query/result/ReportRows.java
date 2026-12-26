package org.aibi.query.result;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a {@code ReportQuery} returned, complete: nothing is ever cut off (架构 §2.6.7). Not a response; the {@code report}
 * module lays it out.
 *
 * @param levels      in the order of {@code ReportQuery.levels()}
 * @param groupValues per group key the value of each group: number {@code n} is at {@code n - 1}. The numbers are in the
 *                    order of the group's direction, nulls last. Empty when no row passes the filters
 */
public record ReportRows(List<LevelRows> levels, Map<String, Object[]> groupValues) {

    public ReportRows {
        levels = List.copyOf(levels);
        groupValues = Collections.unmodifiableMap(new LinkedHashMap<>(groupValues));
    }

    /**
     * Renumbers {@code groupKey} by value, for an owner of the group in another datasource (架构 §2.6.7): its groups
     * keep their numbers, those only found here come after them. Not implemented until #589; nothing calls it.
     *
     * @param ownerValues the owner's {@code groupValues} of {@code groupKey}
     * @param sourceKey   of these rows, only for {@link ReportKeyDetails}
     */
    public ReportRows alignedByValue(String groupKey, Object[] ownerValues, String sourceKey) {
        throw new UnsupportedOperationException("aligning the sources of a report is not implemented yet (#589)");
    }

    /** @param rows sorted by their numbers; the rows of a detail level then as it asked for */
    public record LevelRows(List<Row> rows) {

        public LevelRows {
            rows = List.copyOf(rows);
        }
    }

    /**
     * @param numbers the number, from 1, of the group for each of the level's {@code groupKeys}
     * @param values  the measures, the columns or the unique value; as in {@link QueryResult#rows()}, and
     *                {@link RowsSerializer#writeCell} writes them
     */
    public record Row(int[] numbers, Object[] values) {
    }
}
