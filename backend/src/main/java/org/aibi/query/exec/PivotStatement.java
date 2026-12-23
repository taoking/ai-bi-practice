package org.aibi.query.exec;

import java.util.Objects;

import org.aibi.query.ir.PivotLevel;
import org.aibi.query.sql.render.RenderedSql;

/** One level of a pivot table with the SQL generated for it, as {@link QueryExecutor#executePivot} runs it. */
public record PivotStatement(PivotLevel level, RenderedSql sql) {

    public PivotStatement {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(sql, "sql");
    }
}
