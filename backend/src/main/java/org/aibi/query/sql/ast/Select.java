package org.aibi.query.sql.ast;

import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;

/**
 * One SELECT statement (ADR-003): {@code SELECT projections FROM from [WHERE where] [GROUP BY groupBy]
 * [ORDER BY orderBy] [LIMIT limit]}. Immutable.
 *
 * @param projections at least one; aggregates with group keys, or plain columns without grouping (ADR-002 rule 4)
 * @param where       {@code And} of nothing for no WHERE clause
 * @param groupBy     the grouping expressions, each also in {@code projections}
 * @param limit       rows the database returns at most, or empty for no limit
 */
public record Select(List<Expr> projections, FromItem from, Predicate where, List<Expr> groupBy,
        List<OrderItem> orderBy, OptionalInt limit) {

    public Select {
        projections = List.copyOf(projections);
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(where, "where");
        groupBy = List.copyOf(groupBy);
        orderBy = List.copyOf(orderBy);
        Objects.requireNonNull(limit, "limit");
        if (projections.isEmpty()) {
            throw new IllegalArgumentException("SELECT needs at least one projection");
        }
        boolean hasAllColumns = projections.stream().anyMatch(Expr.AllColumns.class::isInstance);
        if (hasAllColumns && (projections.size() > 1 || !groupBy.isEmpty() || !orderBy.isEmpty())) {
            throw new IllegalArgumentException("SELECT * cannot be combined with other projections, GROUP BY or ORDER BY");
        }
        if (!projections.containsAll(groupBy)) {
            throw new IllegalArgumentException("every GROUP BY expression must be selected");
        }
        // Window functions see the groups if there are any, else the rows: then any selected expression will do.
        List<Expr> numbered = groupBy.isEmpty() && projections.stream().noneMatch(Expr.Aggregate.class::isInstance)
                ? projections : groupBy;
        for (Expr projection : projections) {
            if (projection instanceof Expr.DenseRank rank && !numbered.contains(rank.key().expr())) {
                throw new IllegalArgumentException("a rank must order by a GROUP BY expression, or by a selected one"
                        + " without grouping");
            }
            if (projection instanceof Expr.LongTextCount count && !numbered.contains(count.key())) {
                throw new IllegalArgumentException("long texts can only be counted for a GROUP BY expression, or for a"
                        + " selected one without grouping");
            }
        }
        if (limit.isPresent() && limit.getAsInt() < 0) {
            throw new IllegalArgumentException("limit must not be negative");
        }
    }

    /** {@code true} when {@code where} has nothing in it. */
    public boolean hasWhere() {
        return !(where instanceof Predicate.And and && and.predicates().isEmpty());
    }
}
