package org.aibi.query.sql.ast;

import java.util.Objects;

/** A text column with the rows it is read from: what {@link KeyMatch} and {@link KeyRules} have several of. */
public record KeyColumn(FromItem from, Predicate where, Expr.Column column) {

    public KeyColumn {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(where, "where");
        Objects.requireNonNull(column, "column");
    }
}
