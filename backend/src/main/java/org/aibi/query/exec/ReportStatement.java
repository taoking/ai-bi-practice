package org.aibi.query.exec;

import java.util.Objects;

import org.aibi.query.ir.ReportLevel;
import org.aibi.query.sql.render.RenderedSql;

/** One level of a report with the SQL generated for it, as {@link QueryExecutor#executeReport} runs it. */
public record ReportStatement(ReportLevel level, RenderedSql sql) {

    public ReportStatement {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(sql, "sql");
    }
}
