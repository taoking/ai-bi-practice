package org.aibi.query.sql.ast;

import java.util.Objects;

import org.aibi.common.type.DataType;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.TimeGrain;

/**
 * A value expression: what a query selects, groups by, sorts by and filters on (ADR-003). None of them carries a
 * user value; those only travel in {@link Param}.
 */
public sealed interface Expr {

    /**
     * A column of the query's source. The name comes from synced metadata (ADR-003 rule 2) and the dialect quotes
     * it, so any character is safe, but NUL cannot be quoted and is rejected.
     */
    record Column(String name) implements Expr {

        public Column {
            Identifiers.check(name, "column");
        }
    }

    /** {@code *}: selects every column of a subquery during SQL dry-run and field inference (PRD US-33). */
    record AllColumns() implements Expr {

        public static final AllColumns INSTANCE = new AllColumns();
    }

    /** An aggregate over one column; {@code COUNT_DISTINCT} is {@code COUNT(DISTINCT column)}. */
    record Aggregate(Aggregation function, Expr argument) implements Expr {

        public Aggregate {
            Objects.requireNonNull(function, "function");
            Objects.requireNonNull(argument, "argument");
            if (argument instanceof Aggregate) {
                throw new IllegalArgumentException("aggregates cannot be nested");
            }
            if (argument instanceof AllColumns) {
                throw new IllegalArgumentException("aggregates cannot wrap *");
            }
            if (argument instanceof DenseRank || argument instanceof LongTextCount) {
                throw new IllegalArgumentException("aggregates cannot wrap a window function");
            }
        }
    }

    /**
     * {@code DENSE_RANK() OVER (ORDER BY key)}: numbers the groups of the statement by one of their GROUP BY keys, or the
     * rows of a statement without grouping by a selected expression, which {@link Select} checks (pivot tables and
     * reports, 架构 §2.6.5, §2.6.7). Computed before {@code LIMIT}.
     */
    record DenseRank(OrderItem key) implements Expr {

        public DenseRank {
            Objects.requireNonNull(key, "key");
        }
    }

    /**
     * {@code COUNT(CASE WHEN CHAR_LENGTH(key) > maxLength THEN 1 END) OVER ()}: how many groups of the statement have more
     * than {@code maxLength} characters in a text GROUP BY key, the same in every row; without grouping, how many rows.
     * {@link Select} checks the key as for {@link DenseRank}. Computed before {@code LIMIT}. Not {@code MAX(CHAR_LENGTH(key)) OVER ()}, which takes MariaDB
     * quadratic time (13 seconds for 10000 groups).
     */
    record LongTextCount(Expr key, int maxLength) implements Expr {

        public LongTextCount {
            Objects.requireNonNull(key, "key");
            if (maxLength < 0) {
                throw new IllegalArgumentException("maxLength must not be negative");
            }
        }
    }

    /**
     * A date or date-time truncated to the first day of its {@code grain} (US-23, ADR-003 rule 7); the dialect
     * decides how. Time-zone aware values are already in the datasource's zone: the session time zone is set per
     * query (US-24, 架构 §2.8).
     */
    record TimeBucket(Column column, TimeGrain grain) implements Expr {

        public TimeBucket {
            Objects.requireNonNull(column, "column");
            Objects.requireNonNull(grain, "grain");
        }
    }

    /**
     * A non-{@code UNKNOWN} column converted to its US-24 text form so {@code Predicate.Contains} can search non-string
     * fields in {@code FieldValuesQuery} (PRD US-35). The dialect renders the fixed conversion fragment.
     */
    record AsText(Column column, DataType dataType) implements Expr {

        public AsText {
            Objects.requireNonNull(column, "column");
            Objects.requireNonNull(dataType, "dataType");
            if (dataType == DataType.UNKNOWN) {
                throw new IllegalArgumentException("cannot render UNKNOWN column as text: " + column.name());
            }
        }
    }
}
