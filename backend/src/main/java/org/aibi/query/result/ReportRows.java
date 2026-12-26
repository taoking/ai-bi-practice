package org.aibi.query.result;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;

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
     * Renumbers {@code groupKey} by value, for an owner of the group in another datasource, or for a group that is no text
     * (架构 §2.6.7): its groups keep their numbers, those only found here come after them. Every level that names the group is
     * renumbered, wherever the group is among its {@link LevelRows#groupKeys()}, and sorted again.
     *
     * <p>Numbers are equal by size, texts character by character, everything else as such, and null is equal to null.
     *
     * @param ownerValues the owner's {@code groupValues} of {@code groupKey}
     * @param sourceKey   of these rows, only for {@link ReportKeyDetails}
     * @throws ApiException 422 {@code REPORT_DATA_INVALID} with {@code KEY_AMBIGUOUS} when two groups of the owner, or two of
     *                      these, have the same value
     */
    public ReportRows alignedByValue(String groupKey, Object[] ownerValues, String sourceKey) {
        Map<Object, Integer> owned = byValue(groupKey, ownerValues, null);
        Map<Object, Integer> own = byValue(groupKey, ownValues(groupKey), sourceKey);
        int[] ownerNumbers = new int[own.size()];
        own.forEach((value, number) -> ownerNumbers[number - 1] = owned.getOrDefault(value, 0));
        return renumbered(groupKey, ownerNumbers, ownerValues);
    }

    /** The number of each value. */
    private static Map<Object, Integer> byValue(String groupKey, Object[] values, String sourceKey) {
        Map<Object, Integer> numbers = new HashMap<>();
        for (int i = 0; i < values.length; i++) {
            if (numbers.put(comparable(values[i]), i + 1) != null) {
                throw new ApiException(ErrorCode.REPORT_DATA_INVALID, null,
                        new ReportKeyDetails(ReportKeyDetails.KEY_AMBIGUOUS, groupKey, sourceKey));
            }
        }
        return numbers;
    }

    /** With {@code equals} as {@link #alignedByValue} compares; {@code null}, which a {@code HashMap} takes, stays. */
    private static Object comparable(Object value) {
        return switch (value) {
            case BigDecimal decimal -> decimal.stripTrailingZeros();
            case BigInteger integer -> new BigDecimal(integer).stripTrailingZeros();
            case Long integer -> BigDecimal.valueOf(integer).stripTrailingZeros();
            case null, default -> value;
        };
    }

    /**
     * Gives the groups of {@code groupKey} the numbers they have in the owner of the group. Those the owner does not have come
     * after its last one, in the order they have now. Every level that names the group is sorted again; rows of a detail level
     * with the same numbers keep their order.
     *
     * @param ownerNumbers for each group here the owner's number, 0 if it has none
     * @param ownerValues  the owner's {@code groupValues} of {@code groupKey}
     */
    public ReportRows renumbered(String groupKey, int[] ownerNumbers, Object[] ownerValues) {
        Object[] own = ownValues(groupKey);
        if (ownerNumbers.length != own.length) {
            throw new IllegalArgumentException(ownerNumbers.length + " numbers for " + own.length + " groups");
        }
        List<Object> values = new ArrayList<>(Arrays.asList(ownerValues));
        Set<Integer> taken = new HashSet<>();
        int[] numbers = new int[own.length];
        for (int i = 0; i < own.length; i++) {
            if (ownerNumbers[i] == 0) {
                values.add(own[i]);
                numbers[i] = values.size();
            } else {
                numbers[i] = Objects.checkIndex(ownerNumbers[i] - 1, ownerValues.length) + 1;
            }
            if (!taken.add(numbers[i])) {
                throw new IllegalArgumentException("two groups with the number " + numbers[i]);
            }
        }
        Map<String, Object[]> newValues = new LinkedHashMap<>(groupValues);
        newValues.put(groupKey, values.toArray());
        return new ReportRows(levels.stream().map(level -> level.renumbered(groupKey, numbers)).toList(), newValues);
    }

    private Object[] ownValues(String groupKey) {
        Object[] values = groupValues.get(groupKey);
        if (values == null) {
            throw new IllegalArgumentException("no group " + groupKey);
        }
        return values;
    }

    /**
     * @param groupKeys those of the level in the request: which group each of {@link Row#numbers()} is of
     * @param rows      sorted by their numbers; the rows of a detail level then as it asked for
     */
    public record LevelRows(List<String> groupKeys, List<Row> rows) {

        public LevelRows {
            groupKeys = List.copyOf(groupKeys);
            rows = List.copyOf(rows);
            for (Row row : rows) {
                if (row.numbers().length != groupKeys.size()) {
                    throw new IllegalArgumentException(
                            "a row with " + row.numbers().length + " numbers for the groups " + groupKeys);
                }
            }
        }

        private LevelRows renumbered(String groupKey, int[] newNumbers) {
            int position = groupKeys.indexOf(groupKey);
            if (position < 0) {
                return this;
            }
            List<Row> renumbered = new ArrayList<>(rows.size());
            for (Row row : rows) {
                int[] numbers = row.numbers().clone();
                numbers[position] = newNumbers[numbers[position] - 1];
                renumbered.add(new Row(numbers, row.values(), row.notUnique()));
            }
            // Stable, which keeps the order of the rows of a detail level.
            renumbered.sort((a, b) -> Arrays.compare(a.numbers(), b.numbers()));
            return new LevelRows(groupKeys, renumbered);
        }
    }

    /**
     * @param numbers   the number, from 1, of the group for each of the level's {@code groupKeys}
     * @param values    the measures, the columns or the unique value; as in {@link QueryResult#rows()}, and
     *                  {@link RowsSerializer#writeCell} writes them. Empty when {@code notUnique}
     * @param notUnique this combination has more than one value; only for a {@code ReportQuery.UniqueValue} with
     *                  {@code markNotUnique}
     */
    public record Row(int[] numbers, Object[] values, boolean notUnique) {

        public Row {
            if (notUnique && values.length > 0) {
                throw new IllegalArgumentException("a row that is not unique has no value");
            }
        }

        public Row(int[] numbers, Object[] values) {
            this(numbers, values, false);
        }
    }
}
