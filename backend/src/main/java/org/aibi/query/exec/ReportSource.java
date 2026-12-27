package org.aibi.query.exec;

import java.util.List;
import java.util.Objects;

import org.aibi.common.security.Role;
import org.aibi.query.ir.Source;
import org.aibi.query.request.ReportQuery;

/**
 * One source of a report as {@link QueryExecutor#executeReport} reads it.
 *
 * @param key        for the details of errors; {@code null} when there is only one source, which is not named
 * @param statements in execution order, see {@link org.aibi.query.ir.ReportLevels#of}
 * @param groups     of the request
 * @param role       as in {@link QueryExecutor#execute}, but a VIEWER is told to ask the owner of the report
 * @param source     as in {@link QueryExecutor#execute}
 */
public record ReportSource(String key, List<ReportStatement> statements, List<ReportQuery.Group> groups, Role role,
        Source source) {

    public ReportSource {
        statements = List.copyOf(statements);
        groups = List.copyOf(groups);
        Objects.requireNonNull(role, "role");
    }
}
