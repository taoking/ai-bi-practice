package org.aibi.query.ir;

import java.util.Objects;

import org.aibi.query.request.ReportQuery;

/**
 * One query of a report's source (架构 §2.6.7). {@link ReportLevels} makes them.
 *
 * @param index position in {@link ReportQuery#levels()}, which is not the execution order
 * @param level what was asked for
 * @param ir    what to run; its projection is a {@link Projection.Numbered}
 */
public record ReportLevel(int index, ReportQuery.Level level, QueryIr ir) {

    public ReportLevel {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(ir, "ir");
        if (!(ir.projection() instanceof Projection.Numbered)) {
            throw new IllegalArgumentException("a report level needs a numbered projection");
        }
    }

    /** The outputs: the groups of {@link #level}, the values, the number of each group, and counts of long texts. */
    public Projection.Numbered projection() {
        return (Projection.Numbered) ir.projection();
    }

    /** How many values were asked for. Columns that are only there to sort by come after them. */
    public int valueCount() {
        return switch (level) {
            case ReportQuery.Aggregates aggregates -> aggregates.measures().size();
            case ReportQuery.Detail detail -> detail.columns().size();
            case ReportQuery.UniqueValue ignored -> 1;
        };
    }
}
