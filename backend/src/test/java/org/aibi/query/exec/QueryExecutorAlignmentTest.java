package org.aibi.query.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.pool.DatasourcePoolRegistry;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.KeyAlignment;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.ReportLevels;
import org.aibi.query.ir.SortKey;
import org.aibi.query.ir.Source;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.request.ReportTimeBudget;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.ReportKeyDetails;
import org.aibi.query.result.ReportRows;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.query.sql.render.RenderedSql;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The statement that aligns the text groups of several sources when it fails or is late (架构 §2.6.7), which real databases
 * hardly do once the levels have been read. {@code ReportSourcesQueryIT} has what it returns.
 */
class QueryExecutorAlignmentTest {

    private static final DatasourceHandle PG = QueryExecutorTest.HANDLE;
    private static final DatasourceHandle MYSQL = QueryExecutorTest.MYSQL_HANDLE;
    private static final DatasourceHandle MARIADB = QueryExecutorTest.MARIADB_HANDLE;
    private static final Source TABLE = QueryExecutorTest.TABLE;
    private static final Source SQL_DATASET = QueryExecutorTest.SQL_DATASET;
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final SQLException LEAK = new SQLException("ERROR: column \"leak\" does not exist", "42703");

    /**
     * Three sources with one group, "east", and one level each. The group of the first, its owner, is aligned with that of
     * the third; the second has nothing to do with it.
     */
    private static final class FakeSources {
        final DatasourceHandle handle;
        final Connection connection = mock(Connection.class);
        final List<ReportSource> sources = new ArrayList<>();
        final KeyAlignment alignment;
        /** Source, what it reads and the statement, for each that was about to run. */
        final List<String> progress = new ArrayList<>();
        ReportTimeBudget budget = new ReportTimeBudget(TIMEOUT);
        Duration timeout = TIMEOUT;
        SQLException alignmentFailure;
        long alignmentMillis;
        /** Everything sent on the connection, statements of reports by their names. */
        final List<String> sent = new ArrayList<>();
        /** By what is in {@link #sent}. */
        final Map<String, SQLException> failures = new HashMap<>();
        /** What each check of the rules returns for the two sources; the last one again for more. */
        List<List<String>> rules = List.of(List.of("same", "same"));
        /** What {@link SessionCollation#REPLACEABLE} returns. */
        String replaceable = "utf8mb4_0900_ai_ci";
        final DatasourcePoolRegistry pools = mock(DatasourcePoolRegistry.class);

        FakeSources(DatasourceHandle handle, Role role, Source owner, Source other, Source linked) throws SQLException {
            this(handle, List.of(role, role, role), List.of(owner, other, linked));
        }

        FakeSources(DatasourceHandle handle, List<Role> roles, List<Source> from) throws SQLException {
            this.handle = handle;
            List<ReportQuery.Group> groups = List.of(new ReportQuery.Group("x", 1, null, SortDirection.ASC));
            ReportQuery request = new ReportQuery(QueryEntry.REPORT_DATA, 9, List.of(), groups, List.of(
                    new ReportQuery.Aggregates(List.of("x"), List.of(new ReportQuery.Measure("m", 1, Aggregation.COUNT)))),
                    false);
            DatasetLookup.Dataset dataset = new DatasetLookup.Dataset(9, handle.id(), DatasetKind.TABLE, "s", "t", null,
                    List.of(new DatasetLookup.Field(1, "region", 1, DataType.STRING, false, "region", FieldRole.DIMENSION,
                            null, false)));
            List<KeyAlignment.Member> members = new ArrayList<>();
            for (int i = 0; i < from.size(); i++) {
                QueryIr base = ReportLevels.base(request, dataset, from.get(i), 10);
                RenderedSql sql = new RenderedSql("level of " + i, List.of());
                sources.add(new ReportSource("s" + i, ReportLevels.of(request, dataset.fields(), base, false).stream()
                        .map(level -> new ReportStatement(level, sql)).toList(), groups, roles.get(i), from.get(i)));
                members.add(new KeyAlignment.Member(i, "s" + i, base, ColumnRef.of("region", DataType.STRING)));
            }
            alignment = new KeyAlignment("x", SortKey.Direction.ASC, List.of(members.get(0), members.get(2)));

            when(connection.getAutoCommit()).thenReturn(false);
            Statement session = mock(Statement.class);
            when(session.execute(anyString())).thenAnswer(call -> sent.add(call.getArgument(0)));
            when(connection.createStatement()).thenReturn(session);
            doAnswer(call -> sent.add("rollback")).when(connection).rollback();
            doAnswer(call -> sent.add("abort")).when(connection).abort(any());
            when(connection.prepareStatement(anyString())).thenAnswer(call -> prepare(call.getArgument(0)));
        }

        private int checks;

        private static String nameOf(String sql) {
            return !sql.contains("local_no") && !sql.contains("key_no") ? sql : sql.contains("local_no") ? "alignment" : "rules";
        }

        /** The columns of a level are the group, its number and the measure. */
        private PreparedStatement prepare(String sql) throws SQLException {
            String name = nameOf(sql);
            if (name.equals("rules")) {
                checks++;
            }
            List<String> checked = rules.get(Math.clamp(checks - 1, 0, rules.size() - 1));
            int[] row = {-1};
            ResultSetMetaData meta = mock(ResultSetMetaData.class);
            when(meta.getColumnCount()).thenReturn(name.equals("rules") ? 2 : 3);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getMetaData()).thenReturn(meta);
            when(rs.next()).thenAnswer(call -> ++row[0] < (name.startsWith("level") ? 1 : 2));
            when(rs.getString(anyInt())).thenAnswer(call -> switch (name) {
                case "rules" -> checked.get(row[0]);
                case SessionCollation.REPLACEABLE -> replaceable;
                default -> "east";
            });
            // In the alignment the first column is the position of the source.
            when(rs.getObject(anyInt())).thenAnswer(
                    call -> name.equals("alignment") && call.<Integer>getArgument(0) == 1 ? (long) row[0] : 1L);
            PreparedStatement statement = mock(PreparedStatement.class);
            String[] bound = {""};
            doAnswer(call -> bound[0] = " <- " + call.getArgument(1)).when(statement).setString(anyInt(), anyString());
            when(statement.execute()).thenAnswer(call -> {
                sending(name + bound[0], name);
                return false;
            });
            when(statement.executeQuery()).thenAnswer(call -> {
                sending(name, name);
                if (name.equals("alignment")) {
                    Thread.sleep(alignmentMillis);
                    if (alignmentFailure != null) {
                        throw alignmentFailure;
                    }
                }
                return rs;
            });
            return statement;
        }

        private void sending(String what, String name) throws SQLException {
            sent.add(what);
            if (failures.containsKey(name)) {
                throw failures.get(name);
            }
        }

        /** What was sent in the transaction, that is after the settings that every query makes. */
        List<String> sentInTransaction() {
            return sent.subList(sent.indexOf(handle.kind() == DatabaseKind.POSTGRESQL
                    ? "SELECT set_config('TimeZone', ?, true) <- UTC" : "START TRANSACTION READ ONLY") + 1, sent.size());
        }

        List<ReportRows> run() throws SQLException {
            when(pools.borrow(handle.id())).thenReturn(connection);
            return new QueryExecutor(pools, new JdbcResultMapper()).executeReport(handle, sources, List.of(alignment),
                    timeout, budget, new ReportProgress() {
                        @Override
                        public void running(int source, List<Integer> reads, RenderedSql sql) {
                            progress.add(source + " " + reads + " " + nameOf(sql.sql()));
                        }

                        @Override
                        public void matching(int source) {
                        }

                        @Override
                        public void read(int source, ReportRows rows) {
                        }
                    });
        }

        /** Of the alignment: all other statements have run, and the connection has been given back. */
        ApiException failure() throws SQLException {
            ApiException e = catchThrowableOfType(ApiException.class, this::run);
            assertThat(e).isNotNull();
            assertThat(progress).hasSize(5).last().isEqualTo("0 [0, 2] alignment");
            verify(connection, times(1)).rollback();
            verify(connection, times(1)).close();
            return e;
        }
    }

    private static ApiException failure(Role role, Source owner, Source other, Source linked) throws SQLException {
        FakeSources fake = new FakeSources(PG, role, owner, other, linked);
        fake.alignmentFailure = LEAK;
        return fake.failure();
    }

    /** The caller names the tables that may be to blame after what a statement reads. */
    @Test
    void theStatementsAcrossTheSourcesReadAllThatAreAligned() throws SQLException {
        for (DatasourceHandle handle : List.of(PG, MYSQL, MARIADB)) {
            FakeSources fake = new FakeSources(handle, Role.EDITOR, TABLE, TABLE, TABLE);

            List<ReportRows> rows = fake.run();

            assertThat(rows).hasSize(3).allSatisfy(r -> assertThat(r.groupValues().get("x")).containsExactly("east"));
            assertThat(fake.progress).containsExactly("0 [0, 2] rules", "0 [0] level of 0", "1 [1] level of 1",
                    "2 [2] level of 2", "0 [0, 2] alignment");
        }
    }

    /** The text may quote the SQL of the dataset, whichever of the two it is, and an EDITOR must not see that (#355). */
    @Test
    void anEditorGetsOnlyTheCodeWhenASqlDatasetIsAligned() throws SQLException {
        for (ApiException e : List.of(failure(Role.EDITOR, TABLE, TABLE, SQL_DATASET),
                failure(Role.EDITOR, SQL_DATASET, TABLE, TABLE))) {
            assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
            assertThat(e.getMessage()).isEqualTo("SQL 数据集查询失败（数据库错误码 42703），请联系管理员处理");
            assertThat(e.details()).isEqualTo(new QueryFailedDetails("42703"));
        }

        // The dataset is not in the statement, or the user may see the SQL.
        assertThat(failure(Role.EDITOR, TABLE, SQL_DATASET, TABLE)).hasMessageContaining("leak");
        assertThat(failure(Role.ADMIN, TABLE, TABLE, SQL_DATASET)).hasMessageContaining("leak");
    }

    /** {@code genericErrors} of a source arrives here as the role VIEWER. */
    @Test
    void oneSourceWithGenericErrorsIsEnoughForTheAlignment() throws SQLException {
        for (List<Role> roles : List.of(List.of(Role.ADMIN, Role.ADMIN, Role.VIEWER),
                List.of(Role.VIEWER, Role.ADMIN, Role.ADMIN))) {
            FakeSources fake = new FakeSources(PG, roles, List.of(TABLE, TABLE, TABLE));
            fake.alignmentFailure = LEAK;

            ApiException e = fake.failure();

            assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
            assertThat(e.getMessage()).isEqualTo("报表取数失败，请联系报表所有者");
            assertThat(e.details()).isNull();
        }
    }

    /** The database may let it end late; nothing runs after it that would notice. */
    @Test
    void anAlignmentThatEndsTooLateTimesOut() throws SQLException {
        // Loads the classes, so that the time is that of the statements.
        new FakeSources(PG, Role.EDITOR, TABLE, TABLE, TABLE).run();
        FakeSources fake = new FakeSources(PG, Role.EDITOR, TABLE, TABLE, TABLE);
        fake.timeout = Duration.ofSeconds(1);
        fake.budget = new ReportTimeBudget(fake.timeout);
        // All of the time, so it is late however fast the others were.
        fake.alignmentMillis = 1_000;

        ApiException e = fake.failure();

        assertThat(e.code()).isEqualTo(ErrorCode.QUERY_TIMEOUT);
        assertThat(e.details()).isEqualTo(new QueryTimeoutDetails(1));
        assertThat(fake.budget.remaining()).isZero();
    }

    static Stream<Arguments> collationConflicts() {
        return Stream.concat(
                Stream.of("42P21", "42P22").map(state -> Arguments.of(PG, new SQLException("collations", state))),
                Stream.of(MYSQL, MARIADB).flatMap(handle -> Stream.of(1267, 1270, 1271).map(
                        number -> Arguments.of(handle, new SQLException("Illegal mix of collations", "HY000", number)))));
    }

    @ParameterizedTest
    @MethodSource("collationConflicts")
    void aCollationConflictInTheAlignmentNamesTheFirstLinkedSource(DatasourceHandle handle, SQLException conflict)
            throws SQLException {
        FakeSources fake = new FakeSources(handle, Role.VIEWER, TABLE, TABLE, TABLE);
        fake.alignmentFailure = conflict;

        ApiException e = fake.failure();

        assertThat(e.code()).isEqualTo(ErrorCode.REPORT_DATA_INVALID);
        assertThat(e.details()).isEqualTo(new ReportKeyDetails(ReportKeyDetails.KEY_COLLATION_MISMATCH, "x", "s2"));
        assertThat(e.getCause()).isSameAs(conflict);
    }

    // ---- once more with the collation of the database (#600) ----------------------------------------------------------------

    private static final List<String> LEVELS = List.of("level of 0", "level of 1", "level of 2");
    private static final String RESTORE = SessionCollation.RESTORE + " <- utf8mb4_0900_ai_ci";
    private static final List<String> DIFFERENT = List.of("utf8mb4_general_ci", "utf8mb4_0900_ai_ci");
    private static final List<String> EQUAL = List.of("utf8mb4_general_ci", "utf8mb4_general_ci");

    private static List<String> sent(Object... parts) {
        return Stream.of(parts).flatMap(p -> p instanceof List<?> many ? many.stream() : Stream.of(p)).map(String.class::cast)
                .toList();
    }

    private static FakeSources retried(DatasourceHandle handle) throws SQLException {
        FakeSources fake = new FakeSources(handle, Role.ADMIN, TABLE, TABLE, TABLE);
        fake.rules = List.of(DIFFERENT, EQUAL);
        return fake;
    }

    private static ApiException failure(FakeSources fake) throws SQLException {
        ApiException e = catchThrowableOfType(ApiException.class, fake::run);
        assertThat(e).isNotNull();
        verify(fake.connection, times(1)).close();
        verify(fake.pools, times(1)).borrow(fake.handle.id());
        return e;
    }

    private static void assertMismatch(ApiException e) {
        assertThat(e.code()).isEqualTo(ErrorCode.REPORT_DATA_INVALID);
        assertThat(e.details()).isEqualTo(new ReportKeyDetails(ReportKeyDetails.KEY_COLLATION_MISMATCH, "x", "s2"));
    }

    /** All that is sent, with the settings before the transaction: nothing may be added for a report that could be read. */
    @Test
    void aReportWhoseRulesAgreeSendsNothingElse() throws SQLException {
        FakeSources mysql = new FakeSources(MYSQL, Role.EDITOR, TABLE, TABLE, TABLE);
        mysql.run();
        assertThat(mysql.sent).hasSize(10).startsWith(mysql.sent.getFirst(), "SET time_zone = ? <- +00:00",
                "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ", "START TRANSACTION READ ONLY");
        assertThat(mysql.sent.getFirst()).startsWith("SET SESSION max_execution_time = ");

        for (DatasourceHandle handle : List.of(PG, MYSQL, MARIADB)) {
            FakeSources fake = new FakeSources(handle, Role.EDITOR, TABLE, TABLE, TABLE);
            fake.run();
            assertThat(fake.sentInTransaction()).isEqualTo(sent("rules", LEVELS, "alignment", "rollback"));
        }
    }

    @Test
    void differentRulesAreCheckedOnceMoreWithTheCollationOfTheDatabase() throws SQLException {
        for (DatasourceHandle handle : List.of(MYSQL, MARIADB)) {
            FakeSources fake = retried(handle);

            assertThat(fake.run()).hasSize(3);

            assertThat(fake.sentInTransaction()).isEqualTo(sent("rules", SessionCollation.REPLACEABLE,
                    SessionCollation.USE_DATABASE_DEFAULT, "rules", LEVELS, "alignment", RESTORE, "rollback"));
            assertThat(fake.progress).containsExactly("0 [0, 2] rules", "0 [0, 2] rules", "0 [0] level of 0",
                    "1 [1] level of 1", "2 [2] level of 2", "0 [0, 2] alignment");
            verify(fake.pools, times(1)).borrow(handle.id());
            verify(fake.connection, times(1)).close();
        }
    }

    @Test
    void rulesThatStillDifferAreAnErrorAsBefore() throws SQLException {
        FakeSources fake = retried(MYSQL);
        fake.rules = List.of(DIFFERENT);

        assertMismatch(failure(fake));

        assertThat(fake.sentInTransaction()).isEqualTo(sent("rules", SessionCollation.REPLACEABLE,
                SessionCollation.USE_DATABASE_DEFAULT, "rules", RESTORE, "rollback"));
    }

    /** PostgreSQL; the database has the same collation, not a {@code _ci} one, or is not utf8mb4; it does not tell; it refuses. */
    @Test
    void theCollationStaysWhenThatOfTheDatabaseIsOfNoUse() throws SQLException {
        FakeSources pg = retried(PG);
        assertMismatch(failure(pg));
        assertThat(pg.sentInTransaction()).containsExactly("rules", "rollback");

        FakeSources same = retried(MYSQL);
        same.replaceable = null;
        assertMismatch(failure(same));
        assertThat(same.sentInTransaction()).containsExactly("rules", SessionCollation.REPLACEABLE, "rollback");

        FakeSources silent = retried(MARIADB);
        silent.failures.put(SessionCollation.REPLACEABLE, new SQLException("unknown variable", "HY000", 1193));
        assertMismatch(failure(silent));
        assertThat(silent.sentInTransaction()).containsExactly("rules", SessionCollation.REPLACEABLE, "rollback");

        FakeSources refused = retried(MYSQL);
        refused.failures.put(SessionCollation.USE_DATABASE_DEFAULT, new SQLException("denied", "42000", 1227));
        assertMismatch(failure(refused));
        assertThat(refused.sentInTransaction()).containsExactly("rules", SessionCollation.REPLACEABLE,
                SessionCollation.USE_DATABASE_DEFAULT, RESTORE, "rollback");
    }

    /** Whatever statement it is in: the report is refused for the reason it was refused for before. */
    @Test
    void aConflictOfTheOtherCollationIsReportedAsTheFirstMismatch() throws SQLException {
        for (String statement : List.of("level of 1", "alignment")) {
            FakeSources fake = retried(MARIADB);
            fake.failures.put(statement, new SQLException("Illegal mix of collations", "HY000", 1267));

            assertMismatch(failure(fake));

            assertThat(fake.sentInTransaction()).endsWith(statement, RESTORE, "rollback");
        }
        // Without the other collation it is the error of the source.
        FakeSources first = new FakeSources(MARIADB, Role.ADMIN, TABLE, TABLE, TABLE);
        first.failures.put("level of 1", new SQLException("Illegal mix of collations", "HY000", 1267));
        assertThat(failure(first).code()).isEqualTo(ErrorCode.QUERY_FAILED);
    }

    @Test
    void theCollationIsRestoredAfterErrors() throws SQLException {
        for (SQLException error : List.of(new SQLException("timeout", "HY000", 3024), new SQLException("broken", "HY000", 1105))) {
            FakeSources fake = retried(MYSQL);
            fake.failures.put("level of 1", error);

            assertThat(failure(fake).code()).isEqualTo(error.getErrorCode() == 3024 ? ErrorCode.QUERY_TIMEOUT
                    : ErrorCode.QUERY_FAILED);

            assertThat(fake.sentInTransaction()).endsWith("level of 1", RESTORE, "rollback");
        }
    }

    /** The time is that of the report, not a new one. */
    @Test
    void theRetryIsPartOfTheTimeOfTheReport() throws SQLException {
        // Loads the classes, so that the time is that of the statements.
        new FakeSources(PG, Role.EDITOR, TABLE, TABLE, TABLE).run();
        FakeSources fake = retried(MYSQL);
        fake.timeout = Duration.ofSeconds(1);
        fake.budget = new ReportTimeBudget(fake.timeout);
        fake.alignmentMillis = 1_000;

        assertThat(failure(fake).code()).isEqualTo(ErrorCode.QUERY_TIMEOUT);

        assertThat(fake.sentInTransaction()).endsWith("alignment", RESTORE, "rollback");
        assertThat(fake.budget.remaining()).isZero();
    }

    /** Aborted before the rollback, whose failure makes the pool drop the connection. The report itself is complete. */
    @Test
    void aConnectionWhoseCollationCannotBeRestoredIsAborted() throws SQLException {
        FakeSources fake = retried(MYSQL);
        fake.failures.put(SessionCollation.RESTORE, new SQLException("gone", "08S01"));

        assertThat(fake.run()).hasSize(3);

        assertThat(fake.sentInTransaction()).endsWith("alignment", RESTORE, "abort", "rollback");
    }
}
