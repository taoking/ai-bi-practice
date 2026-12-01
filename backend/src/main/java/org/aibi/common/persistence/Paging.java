package org.aibi.common.persistence;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Builds the list and count statements of a list endpoint (PRD §2.6, 架构 §2.5.5, ADR-005 rule 8):
 *
 * <pre>
 * SELECT &lt;columns&gt; FROM &lt;table&gt; [WHERE (&lt;condition&gt;) AND ... AND (name ILIKE ? ESCAPE '\' OR ...)]
 *   ORDER BY &lt;sort column&gt; ASC|DESC, id ASC LIMIT ? OFFSET ?
 * SELECT count(*) FROM &lt;table&gt; [same WHERE]
 * </pre>
 *
 * <pre>{@code
 * PageResult<Row> page = Paging.from("app_user", "id, username, display_name, role, version")
 *         .search(query.q(), "username", "display_name")
 *         .build(query)
 *         .fetch(jdbcClient, ROW_MAPPER);
 * }</pre>
 *
 * <p>Table, columns, conditions and the sort column are SQL text: pass constants only. Values always go
 * through {@code ?} parameters. Without search text no search condition is added at all; a
 * {@code (? IS NULL OR ...)} condition would fail on PostgreSQL with an untyped null.
 */
public final class Paging {

    private final String table;
    private final String columns;
    private final List<String> conditions = new ArrayList<>();
    private final List<Object> params = new ArrayList<>();

    private Paging(String table, String columns) {
        this.table = Objects.requireNonNull(table, "table");
        this.columns = Objects.requireNonNull(columns, "columns");
    }

    /** @param table table (or constant FROM clause) whose rows have an {@code id} column */
    public static Paging from(String table, String columns) {
        return new Paging(table, columns);
    }

    /**
     * Adds {@code AND (<condition>)}; {@code params} bind its {@code ?} placeholders in order.
     *
     * @throws IllegalArgumentException for a {@code null} value (PR #59 review): {@code column = NULL} never
     *         matches and an untyped null fails on PostgreSQL in other positions; write {@code column IS NULL}
     *         into the condition instead
     */
    public Paging where(String condition, Object... params) {
        Objects.requireNonNull(condition, "condition");
        if (params == null) {
            throw new IllegalArgumentException("where(\"" + condition + "\"): parameters must not be null; "
                    + "write IS NULL into the condition instead");
        }
        for (int i = 0; i < params.length; i++) {
            if (params[i] == null) {
                throw new IllegalArgumentException("where(\"" + condition + "\"): parameter " + (i + 1)
                        + " is null; write IS NULL into the condition instead");
            }
        }
        conditions.add("(" + condition + ")");
        this.params.addAll(List.of(params));
        return this;
    }

    /**
     * Case-insensitive "contains" search over {@code columns}, combined with OR (PRD §2.6). Does nothing
     * when {@code q} is {@code null} or blank.
     */
    public Paging search(String q, String... columns) {
        if (q == null || q.isBlank()) {
            return this;
        }
        if (columns.length == 0) {
            throw new IllegalArgumentException("search needs at least one column");
        }
        String pattern = LikeEscaper.contains(q.strip());
        List<String> parts = new ArrayList<>();
        for (String column : columns) {
            parts.add(column + " ILIKE ? ESCAPE '\\'");
            params.add(pattern);
        }
        conditions.add("(" + String.join(" OR ", parts) + ")");
        return this;
    }

    public PagedSql build(PageQuery query) {
        String where = conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);
        String direction = query.sort().direction() == PageQuery.Direction.ASC ? "ASC" : "DESC";
        String list = "SELECT " + columns + " FROM " + table + where
                + " ORDER BY " + query.sort().field().column() + " " + direction + ", id ASC LIMIT ? OFFSET ?";
        List<Object> listParams = new ArrayList<>(params);
        listParams.add(query.size());
        listParams.add(query.offset());
        String count = "SELECT count(*) FROM " + table + where;
        return new PagedSql(list, listParams, count, List.copyOf(params), query.page(), query.size());
    }

    /** The two statements of one page and their parameters. */
    public record PagedSql(String listSql, List<Object> listParams, String countSql, List<Object> countParams,
            int page, int size) {

        public PagedSql {
            listParams = List.copyOf(listParams);
            countParams = List.copyOf(countParams);
        }

        /** Runs both statements: one page of rows and the total of all matching rows. */
        public <T> PageResult<T> fetch(JdbcClient jdbc, RowMapper<T> mapper) {
            List<T> items = jdbc.sql(listSql).params(listParams).query(mapper).list();
            long total = jdbc.sql(countSql).params(countParams).query(Long.class).single();
            return new PageResult<>(items, page, size, total);
        }
    }
}
