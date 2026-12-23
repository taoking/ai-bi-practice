package org.aibi.query.ir;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.aibi.common.type.DataType;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.ColumnKind;
import org.aibi.query.result.TimeGrain;

/**
 * What the query selects (ADR-002 rule 4), mainly one of these:
 * <ul>
 *   <li>{@link Aggregated}: dimensions (with an optional time grain) and measures, grouped by the dimensions;</li>
 *   <li>{@link Ranked}: an {@link Aggregated} plus a number for each dimension value, and counts of long texts where
 *       needed (pivot tables);</li>
 *   <li>{@link Detail}: plain columns, no aggregation and no grouping (detail table, previews, SQL inference).</li>
 * </ul>
 * {@link #outputs()} lists the result columns in order; sort keys refer to them by position.
 */
public sealed interface Projection {

    /** The result columns in order: dimensions then measures, or the detail columns. */
    List<Output> outputs();

    /** A grouping column, optionally truncated to a time grain (US-23). */
    record Dimension(ColumnRef column, TimeGrain timeGrain) {

        public Dimension {
            Objects.requireNonNull(column, "column");
            if (timeGrain != null && !column.type().isTemporal()) {
                throw new IllegalArgumentException("time grain on a " + column.type() + " column: " + column.name());
            }
            if (column.type() == DataType.UNKNOWN) {
                throw new IllegalArgumentException("cannot group by an UNKNOWN column: " + column.name());
            }
        }

        public static Dimension of(ColumnRef column) {
            return new Dimension(column, null);
        }
    }

    /** An aggregated column. */
    record Measure(ColumnRef column, Aggregation aggregation) {

        public Measure {
            Objects.requireNonNull(column, "column");
            Objects.requireNonNull(aggregation, "aggregation");
            if (!aggregation.accepts(column.type())) {
                throw new IllegalArgumentException(aggregation + " on a " + column.type() + " column: " + column.name());
            }
        }
    }

    /**
     * Grouped by {@code dimensions}. No measures is allowed (field values, US-35); no dimensions is a single row
     * (KPI); both empty is not.
     */
    record Aggregated(List<Dimension> dimensions, List<Measure> measures) implements Projection {

        public Aggregated {
            dimensions = List.copyOf(dimensions);
            measures = List.copyOf(measures);
            if (dimensions.isEmpty() && measures.isEmpty()) {
                throw new IllegalArgumentException("an aggregated projection needs a dimension or a measure");
            }
        }

        @Override
        public List<Output> outputs() {
            List<Output> outputs = new ArrayList<>(dimensions.size() + measures.size());
            for (int i = 0; i < dimensions.size(); i++) {
                Dimension d = dimensions.get(i);
                // A time bucket is a DATE whatever the column was (ADR-003 rule 7).
                boolean bucketed = d.timeGrain() != null;
                outputs.add(new Output("d" + i, ColumnKind.DIMENSION, d.column(),
                        bucketed ? DataType.DATE : d.column().type(), !bucketed && d.column().tzAware(), null,
                        d.timeGrain()));
            }
            for (int i = 0; i < measures.size(); i++) {
                Measure m = measures.get(i);
                DataType type = m.aggregation().resultType(m.column().type());
                boolean tzAware = type == DataType.DATETIME && m.column().tzAware();
                outputs.add(new Output("m" + i, ColumnKind.MEASURE, m.column(), type, tzAware, m.aggregation(), null));
            }
            return outputs;
        }
    }

    /**
     * {@code aggregated} followed by one rank per dimension, in the same order (pivot tables, 架构 §2.6.5):
     * {@code DENSE_RANK() OVER (ORDER BY dimension)}, ascending with nulls last whatever the sort of the query. Statements
     * with the same source and filter give a dimension value the same rank, so their rows can be matched by the ranks of
     * the dimensions they share. The values themselves do not work for that: on a case-insensitive collation each
     * statement may return another spelling of the same group. The rank is not affected by the limit.
     *
     * <p>Long texts do not have reliable ranks on MySQL and MariaDB, which sort by the first 1024 bytes
     * ({@code max_sort_length}); only MySQL's {@code 0900} collations sort the whole text. Of values that only differ after
     * that, several may share a rank, or one may have several, and the rows of one value may come between those of another.
     * It moves the ranks after them as well, so the rows that are read do not always show it. With {@code countLongTexts}
     * the ranks are therefore followed by a count for each text dimension: how many groups have a value of more than
     * {@value #MAX_TEXT_LENGTH} characters, also counting those that the limit leaves out.
     * {@code PivotMatcher} refuses any. {@value #MAX_TEXT_LENGTH} characters are 1024 bytes at 4 bytes each, but that is
     * not a guarantee: some collations need more for a few characters, such as U+337F (架构 §2.6.5).
     *
     * <p>Ranks and counts are internal to the query module and never part of a response.
     *
     * @param countLongTexts whether to add the counts; needed where the database may sort by the beginning of a text only
     */
    record Ranked(Aggregated aggregated, boolean countLongTexts) implements Projection {

        /** Longest text, in characters (code points), whose rank is trusted. */
        public static final int MAX_TEXT_LENGTH = 256;

        public Ranked {
            Objects.requireNonNull(aggregated, "aggregated");
        }

        /** How many outputs come before the ranks: the dimensions and measures. */
        public int valueCount() {
            return aggregated.dimensions().size() + aggregated.measures().size();
        }

        /** Position in {@link #outputs()} of the rank of dimension number {@code dimension} (from 0). */
        public int rankOutput(int dimension) {
            return valueCount() + Objects.checkIndex(dimension, aggregated.dimensions().size());
        }

        /** Position in {@link #outputs()} of the first count of long texts; the number of outputs if there are none. */
        public int firstLongTextOutput() {
            return valueCount() + aggregated.dimensions().size();
        }

        /** The dimensions (from 0) that have a count of long texts, in the order of these outputs. */
        public List<Integer> textDimensions() {
            List<Integer> found = new ArrayList<>();
            for (int i = 0; countLongTexts && i < aggregated.dimensions().size(); i++) {
                Dimension d = aggregated.dimensions().get(i);
                if (d.column().type() == DataType.STRING) {
                    found.add(i);
                }
            }
            return found;
        }

        @Override
        public List<Output> outputs() {
            List<Output> outputs = new ArrayList<>(aggregated.outputs());
            for (int i = 0; i < aggregated.dimensions().size(); i++) {
                outputs.add(internal("r" + i, i));
            }
            textDimensions().forEach(i -> outputs.add(internal("l" + i, i)));
            return outputs;
        }

        private Output internal(String key, int dimension) {
            return new Output(key, ColumnKind.COLUMN, aggregated.dimensions().get(dimension).column(), DataType.INTEGER, false,
                    null, null);
        }
    }

    /** Plain columns, values as stored. */
    record Detail(List<ColumnRef> columns) implements Projection {

        public Detail {
            columns = List.copyOf(columns);
            if (columns.isEmpty()) {
                throw new IllegalArgumentException("a detail projection needs at least one column");
            }
        }

        @Override
        public List<Output> outputs() {
            List<Output> outputs = new ArrayList<>(columns.size());
            for (int i = 0; i < columns.size(); i++) {
                ColumnRef c = columns.get(i);
                outputs.add(new Output("c" + i, ColumnKind.COLUMN, c, c.type(), c.tzAware(), null, null));
            }
            return outputs;
        }
    }

    /**
     * Selects every column ({@code SELECT *}) of a subquery when the result columns are not known ahead of time
     * (SQL dry-run and SQL field inference, 架构 §2.6.1). {@link #outputs()} is empty because columns are inferred
     * from {@code ResultSetMetaData} at execution time.
     */
    record AllColumns() implements Projection {

        public static final AllColumns INSTANCE = new AllColumns();

        @Override
        public List<Output> outputs() {
            return List.of();
        }
    }

    /**
     * One result column as the projection produces it.
     *
     * @param key     {@code d0}, {@code m0}, {@code r0}, {@code l0}, {@code c0}...; the request layer renames dimensions to series
     *                ({@code s0}) where the spec says so (Sprint 3)
     * @param column  the source column
     * @param type    type of the produced value, which the result mapper reads (openapi.yaml
     *                {@code ResultColumn.dataType})
     * @param tzAware the produced value is a time-zone aware date-time
     */
    record Output(String key, ColumnKind kind, ColumnRef column, DataType type, boolean tzAware,
            Aggregation aggregation, TimeGrain timeGrain) {
    }
}
