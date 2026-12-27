package org.aibi.query.exec;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.stream.IntStream;

import org.aibi.common.error.ApiException;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.pool.DatasourcePoolRegistry;
import org.aibi.datasource.session.ReadOnlySession;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.KeyAlignment;
import org.aibi.query.ir.PivotLevel;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.Source;
import org.aibi.query.plan.KeyAlignmentSql;
import org.aibi.query.request.ReportTimeBudget;
import org.aibi.query.result.ColumnKind;
import org.aibi.query.result.InferredColumn;
import org.aibi.query.result.ReportRows;
import org.aibi.query.sql.dialect.Dialect;
import org.aibi.query.sql.render.RenderedSql;
import org.springframework.stereotype.Component;

/**
 * Runs generated SQL on a datasource (架构 §2.6.2 step 5): a pooled connection, the read-only transaction with
 * statement timeout and session time zone of {@link ReadOnlySession} (ADR-006 §3), {@code setMaxRows(limit + 1)}
 * to tell whether the result was truncated (US-25), values bound as parameters only.
 *
 * <p>The only place in the query module that borrows a connection (ArchUnit, 架构 §2.4 rule 2).
 */
@Component
public class QueryExecutor {

    private final DatasourcePoolRegistry pools;
    private final ResultMapper mapper;

    public QueryExecutor(DatasourcePoolRegistry pools, ResultMapper mapper) {
        this.pools = pools;
        this.mapper = mapper;
    }

    /**
     * @param columns what each result column holds, in order; the statement must return exactly these
     * @param limit   rows to return; one more is fetched to set {@code truncated}
     * @param timeout statement timeout from configuration ({@code BI_QUERY_TIMEOUT_SECONDS}), never from the user
     * @param role    who runs the query: a VIEWER never sees the database's error text (架构 §2.6.3)
     * @param source  what the query reads, after the policy: an EDITOR sees the error text only for a
     *                {@link Source.Table} (架构 §2.6.3, #355)
     * @throws IllegalStateException when the SQL's placeholders do not match its parameters (checked before a
     *                               connection is borrowed) or the statement returns other columns: a bug, 500
     * @throws ApiException          {@code QUERY_BUSY}, {@code QUERY_TIMEOUT}, {@code DATASOURCE_UNAVAILABLE} or
     *                               {@code QUERY_FAILED} by the dialect's {@code mapError}, with message and
     *                               details as {@link ExecutionErrors} describes. {@code NOT_FOUND} and
     *                               {@code CREDENTIAL_DECRYPT_FAILED} come from the pool unchanged
     */
    public ExecutionResult execute(DatasourceHandle datasource, RenderedSql sql, List<Projection.Output> columns,
            int limit, Duration timeout, Role role, Source source) {
        Objects.requireNonNull(timeout, "timeout");
        Objects.requireNonNull(role, "role");
        checkStatement(sql, limit);
        try (Connection connection = pools.borrow(datasource.id())) {
            return ReadOnlySession.withReadOnly(connection, datasource.kind(), timeout, datasource.timezone(),
                    c -> run(c, datasource, sql, columns, limit, timeout));
        } catch (SQLException e) {
            throw ExecutionErrors.of(e, datasource, source, role, timeout, null);
        }
    }

    /**
     * Executes a dynamic-schema query ({@code SELECT * FROM (<validatedSql>) AS t LIMIT ...}) for SQL dry-run and
     * SQL field inference (架构 §2.6.1, PRD US-33): infers column names and system types from
     * {@code ResultSetMetaData}, then reads up to {@code limit} rows using {@link ResultMapper}.
     */
    public DynamicExecutionResult executeDynamic(DatasourceHandle datasource, RenderedSql sql, int limit,
            Duration timeout, Role role, Source source, SqlLocationContext location) {
        Objects.requireNonNull(timeout, "timeout");
        Objects.requireNonNull(role, "role");
        checkStatement(sql, limit);
        try (Connection connection = pools.borrow(datasource.id())) {
            return ReadOnlySession.withReadOnly(connection, datasource.kind(), timeout, datasource.timezone(),
                    c -> runDynamic(c, datasource, sql, limit, timeout));
        } catch (SQLException e) {
            throw ExecutionErrors.of(e, datasource, source, role, timeout, location);
        }
    }

    /**
     * Runs the statements of a pivot table on one connection and one snapshot of the data
     * ({@link ReadOnlySession#withMetadataSnapshot}), then puts their rows together ({@link PivotMatcher}, 架构 §2.6.5).
     *
     * <p>{@code timeout} is for all statements together: each is given what the ones before it left, and it is an error if the
     * last one ends after it. Waiting for the
     * connection does not count, as for other queries.
     *
     * @param statements in execution order, see {@link org.aibi.query.ir.PivotLevels#of}
     * @param role       as in {@link #execute}; the same for every statement
     * @param source     as in {@link #execute}; the same for every statement
     * @param progress   told the position (from 1) of each statement before it runs, and 0 when all have run, so that the
     *                   caller knows which one an exception is about
     * @throws ApiException as {@link #execute}; 422 {@code PIVOT_TOO_MANY_COLUMNS} when the column totals do not fit their
     *                      limit, before the other statements run; 502 {@code QUERY_FAILED} when a statement has long
     *                      texts, before the next one runs, or when the levels do not fit together
     */
    public PivotRows executePivot(DatasourceHandle datasource, List<PivotStatement> statements, Duration timeout,
            Role role, Source source, IntConsumer progress) {
        Objects.requireNonNull(timeout, "timeout");
        Objects.requireNonNull(role, "role");
        List<LevelRows> results = new ArrayList<>(statements.size());
        statements.forEach(statement -> checkStatement(statement.sql(), statement.level().ir().limit()));
        List<Step> steps = statements.stream().map(statement -> {
            PivotLevel level = statement.level();
            return new Step(level.ir(), statement.sql(), result -> {
                // Before counting the columns: a long text may be returned many times, as if it were many columns.
                PivotMatcher.checkNoLongTexts(level, result);
                if (level.isColumnTotals() && result.truncated()) {
                    throw ExecutionErrors.pivotTooManyColumns();
                }
                results.add(result);
            });
        }).toList();
        runInOneSnapshot(datasource, timeout, timeout, spent -> { },
                e -> ExecutionErrors.of(e, datasource, source, role, timeout, null), snapshot -> {
                    for (int i = 0; i < steps.size(); i++) {
                        Step step = steps.get(i);
                        progress.accept(i + 1);
                        step.check().accept(snapshot.read(step.sql(), step.ir()));
                    }
                    snapshot.checkTime();
                    return null;
                });
        progress.accept(0);
        return PivotMatcher.match(statements.stream().map(PivotStatement::level).toList(), results);
    }

    /** One of several statements; {@code check} gets its rows and may refuse them before the next one runs. */
    private record Step(QueryIr ir, RenderedSql sql, Consumer<LevelRows> check) {
    }

    /**
     * Runs the statements of a report's sources in one datasource like those of a pivot table: one connection, one snapshot,
     * one timeout. Each is checked before the next one runs ({@link ReportMatcher}, 架构 §2.6.7). Around them come those that
     * read several sources ({@link KeyAlignmentSql}, {@link KeyMatcher}): first one that tells whether the texts to be aligned
     * are compared by the same rule, and at the end one per alignment. On MySQL and MariaDB, when they are not, the check and
     * all that follows run once with the default collation of the database if that ignores case ({@link SessionCollation}).
     *
     * @param alignments text groups; the linked sources get the owner's numbers for them
     * @param timeout    as configured, for messages
     * @param budget     the time that is left, also across datasources. What is used from borrowing the connection to giving it
     *                   back is taken off, whatever happens
     * @return the rows of each source, in the order of {@code sources}
     * @throws ApiException as {@link #execute}; for a statement, before the next one runs: 502 {@code QUERY_FAILED} when its
     *                      groups have long texts, 422 {@code REPORT_DATA_INVALID} when a value is not unique or texts cannot
     *                      be aligned, 422 {@code REPORT_TOO_LARGE} when it has more rows than its limit; 502
     *                      {@code QUERY_FAILED} when the levels do not fit together
     */
    public List<ReportRows> executeReport(DatasourceHandle datasource, List<ReportSource> sources,
            List<KeyAlignment> alignments, Duration timeout, ReportTimeBudget budget, ReportProgress progress) {
        Objects.requireNonNull(timeout, "timeout");
        sources.forEach(source -> source.statements()
                .forEach(statement -> checkStatement(statement.sql(), statement.level().ir().limit())));
        if (budget.remaining().isZero()) {
            throw ExecutionErrors.timedOut(timeout, null);
        }
        ReportRun run = new ReportRun(datasource, sources, alignments, timeout, progress);
        runInOneSnapshot(datasource, timeout, budget.remaining(), budget::spend,
                run.errors(IntStream.range(0, sources.size()).boxed().toList()), snapshot -> {
                    run.all(snapshot);
                    return null;
                });
        return List.of(run.rows);
    }

    /** What {@link #executeReport} does in its snapshot. */
    private static final class ReportRun {
        final DatasourceHandle datasource;
        final List<ReportSource> sources;
        final List<KeyAlignment> alignments;
        final Duration timeout;
        final ReportProgress progress;
        final ReportRows[] rows;
        /** What the check found with the collation that connections have; set while that of the database is used instead. */
        ApiException retriedAfter;

        ReportRun(DatasourceHandle datasource, List<ReportSource> sources, List<KeyAlignment> alignments,
                Duration timeout, ReportProgress progress) {
            this.datasource = datasource;
            this.sources = sources;
            this.alignments = alignments;
            this.timeout = timeout;
            this.progress = progress;
            this.rows = new ReportRows[sources.size()];
        }

        /**
         * Errors of a statement that reads all of {@code reads}: as strict as for any of them, since the text may be about each
         * (架构 §2.6.7).
         */
        Function<SQLException, ApiException> errors(List<Integer> reads) {
            List<ReportSource> read = reads.stream().map(sources::get).toList();
            Role role = read.stream().map(ReportSource::role).filter(r -> r == Role.VIEWER).findFirst()
                    .orElse(read.getFirst().role());
            Source source = read.stream().map(ReportSource::source).filter(s -> !(s instanceof Source.Table)).findFirst()
                    .orElse(read.getFirst().source());
            // Conflicts that only the other collation leads to: the report could not be read before, and that is what to say.
            return e -> retriedAfter != null && ExecutionErrors.isCollationConflict(e, datasource.kind()) ? retriedAfter
                    : ExecutionErrors.ofReport(e, datasource, source, role, timeout);
        }

        /**
         * The rules are checked before any source is read. So when they differ, nothing has to be read again in another
         * collation, and all is still from the one snapshot.
         */
        void all(Snapshot snapshot) {
            if (alignments.isEmpty()) {
                read(snapshot, List.of());
                return;
            }
            List<List<String>> rules = rules(snapshot);
            ApiException mismatch = mismatch(rules);
            if (mismatch == null) {
                read(snapshot, rules);
            } else if (!datasource.kind().isMysqlFamily()
                    || !snapshot.withDatabaseCollation(() -> retry(snapshot, mismatch))) {
                throw mismatch;
            }
        }

        private void retry(Snapshot snapshot, ApiException mismatch) {
            retriedAfter = mismatch;
            List<List<String>> rules = rules(snapshot);
            if (mismatch(rules) != null) {
                throw mismatch;
            }
            read(snapshot, rules);
        }

        private void read(Snapshot snapshot, List<List<String>> rules) {
            for (int i = 0; i < sources.size(); i++) {
                readSource(snapshot, i);
            }
            for (int i = 0; i < alignments.size(); i++) {
                align(snapshot, alignments.get(i), rules.get(i));
            }
        }

        private void readSource(Snapshot snapshot, int position) {
            ReportSource source = sources.get(position);
            ReportMatcher matcher = new ReportMatcher(source.key());
            List<Integer> itself = List.of(position);
            for (ReportStatement statement : source.statements()) {
                progress.running(position, itself, statement.sql());
                matcher.add(statement.level(), snapshot.read(statement.sql(), statement.level().ir(), errors(itself)));
            }
            snapshot.checkTime();
            progress.matching(position);
            rows[position] = matcher.match(source.groups());
            progress.read(position, rows[position]);
        }

        /** Per alignment, the rules of its members; {@code null} for one without data. */
        private List<List<String>> rules(Snapshot snapshot) {
            List<KeyAlignment.Member> members = alignments.stream().flatMap(a -> a.members().stream()).toList();
            List<Integer> reads = members.stream().map(KeyAlignment.Member::source).distinct().toList();
            RenderedSql sql = KeyAlignmentSql.rules(alignments, datasource.kind());
            progress.running(alignments.getFirst().owner().source(), reads, sql);
            LevelRows result = snapshot.read(sql, KEY_RULES, members.size(), errors(reads));
            snapshot.checkTime();
            if (result.truncated() || result.rows().size() != members.size()) {
                throw new IllegalStateException(result.rows().size() + " rules for " + members.size() + " keys");
            }
            List<List<String>> rules = new ArrayList<>();
            int next = 0;
            for (KeyAlignment alignment : alignments) {
                rules.add(result.rows().subList(next, next += alignment.members().size()).stream()
                        .map(row -> (String) row.get(1)).toList());
            }
            return rules;
        }

        /** {@code null} when the texts of every alignment are compared by one rule. */
        private ApiException mismatch(List<List<String>> rules) {
            try {
                for (int i = 0; i < alignments.size(); i++) {
                    KeyMatcher.checkRules(alignments.get(i), rules.get(i));
                }
                return null;
            } catch (ApiException e) {
                return e;
            }
        }

        private void align(Snapshot snapshot, KeyAlignment alignment, List<String> rules) {
            // MySQL and MariaDB: a column without data may have another collation, which would then be used for all.
            List<KeyAlignment.Member> withData = IntStream.range(0, rules.size()).filter(i -> rules.get(i) != null)
                    .mapToObj(alignment.members()::get).toList();
            LevelRows result = new LevelRows(List.of(), null);
            if (!withData.isEmpty()) {
                Dialect dialect = Dialect.forKind(datasource.kind());
                boolean asText = rules.stream().filter(Objects::nonNull).noneMatch(dialect::comparesByType);
                // The levels have no more groups than rows.
                int limit = withData.stream().mapToInt(m -> m.base().limit()).reduce(0, Math::addExact);
                RenderedSql sql = KeyAlignmentSql.match(withData, alignment.direction(), asText, limit, datasource.kind());
                progress.running(alignment.owner().source(), alignment.sources(), sql);
                Function<SQLException, ApiException> errors = errors(alignment.sources());
                result = snapshot.read(sql, KEY_MATCH, limit, e -> retriedAfter == null
                        && ExecutionErrors.isCollationConflict(e, datasource.kind())
                        ? ExecutionErrors.keyCollationMismatch(alignment.groupKey(), alignment.firstLinked().sourceKey(), e)
                        : errors.apply(e));
                snapshot.checkTime();
            }
            KeyMatcher.align(alignment, withData, result, rows);
        }
    }

    /** The columns of {@link KeyAlignmentSql#rules}. */
    private static final List<Projection.Output> KEY_RULES = List.of(output("key_no", DataType.INTEGER),
            output("rule", DataType.STRING));
    /** The columns of {@link KeyAlignmentSql#match}. */
    private static final List<Projection.Output> KEY_MATCH = List.of(output("src", DataType.INTEGER),
            output("local_no", DataType.INTEGER), output("no", DataType.INTEGER));

    private static Projection.Output output(String name, DataType type) {
        return new Projection.Output(name, ColumnKind.COLUMN, ColumnRef.of(name, type), type, false, null, null);
    }

    /**
     * @param timeout as configured, for messages
     * @param left    how much of it there is for all statements together
     * @param spent   told how long the connection was used, whatever happened
     * @param error   for what goes wrong outside of a statement that has its own
     */
    private void runInOneSnapshot(DatasourceHandle datasource, Duration timeout, Duration left, Consumer<Duration> spent,
            Function<SQLException, ApiException> error, Function<Snapshot, Void> work) {
        try (Connection connection = pools.borrow(datasource.id())) {
            long started = System.nanoTime();
            try {
                ReadOnlySession.withMetadataSnapshot(connection, datasource.kind(), left, datasource.timezone(),
                        c -> work.apply(new Snapshot(c, datasource, timeout, started + left.toNanos(), error)));
            } finally {
                spent.accept(Duration.ofNanos(System.nanoTime() - started));
            }
        } catch (SQLException e) {
            throw error.apply(e);
        }
    }

    /** One connection in a read-only transaction whose statements all see the same data and share one deadline. */
    private final class Snapshot {
        private final Connection connection;
        private final DatasourceHandle datasource;
        private final Duration timeout;
        private final long deadline;
        private final Function<SQLException, ApiException> error;

        Snapshot(Connection connection, DatasourceHandle datasource, Duration timeout, long deadline,
                Function<SQLException, ApiException> error) {
            this.connection = connection;
            this.datasource = datasource;
            this.timeout = timeout;
            this.deadline = deadline;
            this.error = error;
        }

        LevelRows read(RenderedSql sql, QueryIr ir) {
            return read(sql, ir, error);
        }

        LevelRows read(RenderedSql sql, QueryIr ir, Function<SQLException, ApiException> error) {
            return read(sql, ir.projection().outputs(), ir.limit(), error);
        }

        LevelRows read(RenderedSql sql, List<Projection.Output> columns, int limit,
                Function<SQLException, ApiException> error) {
            checkStatement(sql, limit);
            long left = checkTime();
            try {
                return QueryExecutor.this.read(connection, datasource, sql, columns, limit, Duration.ofNanos(left),
                        (rs, rows) -> new LevelRows(rows, rs.next() ? readRow(rs, columns, datasource) : null));
            } catch (SQLException e) {
                throw error.apply(e);
            }
        }

        /**
         * Runs {@code work} with the default collation of the database, in the same transaction and until the same deadline.
         * Afterwards the connection is as before, or not used again.
         *
         * @return {@code false} when it has not run: the collation would be the same or tells upper from lower case, the
         *         database is not utf8mb4, or it does not tell or refuses
         */
        boolean withDatabaseCollation(Runnable work) {
            String own = SessionCollation.replaceable(connection, Duration.ofNanos(checkTime())).orElse(null);
            if (own == null) {
                return false;
            }
            try {
                if (!SessionCollation.useDatabaseDefault(connection, Duration.ofNanos(checkTime()))) {
                    return false;
                }
                work.run();
                return true;
            } finally {
                // Whatever happened: a SET that was interrupted may have taken effect.
                SessionCollation.restore(connection, own);
            }
        }

        /**
         * To be called after the last statement too: the database cancels one up to 3 seconds late (whole seconds, + 2), so it
         * may have ended after the deadline.
         *
         * @return the nanoseconds that are left
         */
        long checkTime() {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                throw ExecutionErrors.timedOut(timeout, null);
            }
            return left;
        }
    }

    private static void checkStatement(RenderedSql sql, int limit) {
        int placeholders = RenderedSql.placeholderCount(sql.sql());
        if (placeholders != sql.params().size()) {
            throw new IllegalStateException(
                    "generated SQL has " + placeholders + " placeholders but " + sql.params().size() + " parameters");
        }
        if (limit < 0 || limit == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("limit out of range: " + limit);
        }
    }

    private ExecutionResult run(Connection connection, DatasourceHandle datasource, RenderedSql sql,
            List<Projection.Output> columns, int limit, Duration timeout) throws SQLException {
        // The row after the limit is not read: a value in it that cannot be read must not fail the rows that are shown.
        return read(connection, datasource, sql, columns, limit, timeout,
                (rs, rows) -> new ExecutionResult(rows, rs.next()));
    }

    /** What to make of the first {@code limit} rows; {@code rs} is on the last of them. */
    @FunctionalInterface
    private interface RowsEnd<T> {
        T of(ResultSet rs, List<List<Object>> rows) throws SQLException;
    }

    private <T> T read(Connection connection, DatasourceHandle datasource, RenderedSql sql,
            List<Projection.Output> columns, int limit, Duration timeout, RowsEnd<T> end) throws SQLException {
        try (PreparedStatement statement = ReadOnlySession.prepare(connection, sql.sql(), timeout)) {
            statement.setMaxRows(limit + 1);
            List<Object> params = sql.params();
            for (int i = 0; i < params.size(); i++) {
                statement.setObject(i + 1, params.get(i));
            }
            try (ResultSet rs = statement.executeQuery()) {
                int count = rs.getMetaData().getColumnCount();
                if (count != columns.size()) {
                    throw new IllegalStateException("statement returned " + count + " columns, expected " + columns.size());
                }
                List<List<Object>> rows = new ArrayList<>();
                while (rows.size() < limit && rs.next()) {
                    rows.add(readRow(rs, columns, datasource));
                }
                return end.of(rs, rows);
            }
        }
    }

    private List<Object> readRow(ResultSet rs, List<Projection.Output> columns, DatasourceHandle datasource)
            throws SQLException {
        List<Object> row = new ArrayList<>(columns.size());
        for (int i = 0; i < columns.size(); i++) {
            row.add(mapper.read(rs, i + 1, columns.get(i), datasource.kind(), datasource.timezone()));
        }
        return row;
    }

    private DynamicExecutionResult runDynamic(Connection connection, DatasourceHandle datasource, RenderedSql sql,
            int limit, Duration timeout) throws SQLException {
        try (PreparedStatement statement = ReadOnlySession.prepare(connection, sql.sql(), timeout)) {
            statement.setMaxRows(limit + 1);
            List<Object> params = sql.params();
            for (int i = 0; i < params.size(); i++) {
                statement.setObject(i + 1, params.get(i));
            }
            try (ResultSet rs = statement.executeQuery()) {
                List<InferredColumn> inferred = ResultSetTypeMapper.inferColumns(rs.getMetaData(), datasource.kind());
                if (limit == 0) {
                    return new DynamicExecutionResult(inferred, List.of(), false);
                }
                List<Projection.Output> outputs = new ArrayList<>(inferred.size());
                for (int i = 0; i < inferred.size(); i++) {
                    InferredColumn col = inferred.get(i);
                    String safeName = col.columnName().isEmpty() ? "c" + i : col.columnName();
                    outputs.add(new Projection.Output("c" + i, ColumnKind.COLUMN,
                            new ColumnRef(safeName, col.dataType(), col.tzAware()),
                            col.dataType(), col.tzAware(), null, null));
                }
                List<List<Object>> rows = new ArrayList<>();
                while (rows.size() < limit && rs.next()) {
                    List<Object> row = new ArrayList<>(inferred.size());
                    for (int i = 0; i < inferred.size(); i++) {
                        row.add(mapper.read(rs, i + 1, outputs.get(i), datasource.kind(), datasource.timezone()));
                    }
                    rows.add(row);
                }
                return new DynamicExecutionResult(inferred, rows, rs.next());
            }
        }
    }
}
