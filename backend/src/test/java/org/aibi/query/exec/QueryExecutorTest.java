package org.aibi.query.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.pool.DatasourcePoolRegistry;
import org.aibi.datasource.session.ReadOnlySession;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.PivotLevel;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.ReportLevel;
import org.aibi.query.ir.ReportLevels;
import org.aibi.query.ir.Source;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.request.ReportTimeBudget;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.QueryRowsLimitDetails;
import org.aibi.query.result.ReportRows;
import org.aibi.query.result.ValueNotUniqueDetails;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.query.sql.render.RenderedSql;
import org.aibi.query.sqlguard.SqlGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.InOrder;

/** What the executor decides before and around the database; the database side is in {@code QueryPipelineIT}. */
class QueryExecutorTest {

    static final DatasourceHandle HANDLE = new DatasourceHandle(3, DatabaseKind.POSTGRESQL, ZoneId.of("UTC"),
            new ConnectionIdentity("db.example", 5432, "sample", "bi_reader"));
    static final List<Projection.Output> ONE_COLUMN =
            new Projection.Detail(List.of(ColumnRef.of("region", DataType.STRING))).outputs();
    static final Duration TIMEOUT = Duration.ofSeconds(5);
    static final Source TABLE = new Source.Table("sample", "regions");
    static final Source SQL_DATASET = new Source.SqlDataset(
            new SqlGuard().validate("SELECT region FROM \"sample\".\"regions\"", DatabaseKind.POSTGRESQL));

    DatasourcePoolRegistry pools = mock(DatasourcePoolRegistry.class);
    QueryExecutor executor = new QueryExecutor(pools, new JdbcResultMapper());

    @Test
    void placeholdersMustMatchParametersBeforeAConnectionIsBorrowed() {
        RenderedSql tooFewParams = new RenderedSql("SELECT \"region\" FROM t WHERE a = ? AND b = ?", List.of("x"));
        RenderedSql tooManyParams = new RenderedSql("SELECT \"region?\" FROM t", List.of("x"));

        assertThatThrownBy(() -> executor.execute(HANDLE, tooFewParams, ONE_COLUMN, 10, TIMEOUT, Role.EDITOR, TABLE))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("2 placeholders but 1 parameters");
        assertThatThrownBy(() -> executor.execute(HANDLE, tooManyParams, ONE_COLUMN, 10, TIMEOUT, Role.EDITOR, TABLE))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("0 placeholders but 1 parameters");
        verifyNoInteractions(pools);
    }

    @Test
    void anOutOfRangeLimitIsRejectedBeforeBorrowing() {
        RenderedSql sql = new RenderedSql("SELECT \"region\" FROM t", List.of());

        assertThatThrownBy(() -> executor.execute(HANDLE, sql, ONE_COLUMN, -1, TIMEOUT, Role.EDITOR, TABLE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> executor.execute(HANDLE, sql, ONE_COLUMN, Integer.MAX_VALUE, TIMEOUT, Role.EDITOR, TABLE))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(pools);
    }

    @Test
    void noFreeConnectionIsQueryBusy() throws SQLException {
        when(pools.borrow(3)).thenThrow(new SQLTransientConnectionException("ds-3 - Connection is not available"));

        assertThatThrownBy(() -> executor.execute(HANDLE, new RenderedSql("SELECT 1", List.of()), ONE_COLUMN, 1, TIMEOUT, Role.EDITOR, TABLE))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.QUERY_BUSY));
    }

    // ---- error mapping (架构 §2.6.3, ADR-006 §3): the dialect's mapError, message by role and source ---

    static final DatasourceHandle MYSQL_HANDLE = new DatasourceHandle(4, DatabaseKind.MYSQL, ZoneId.of("UTC"),
            new ConnectionIdentity("mysql.example", 3306, "sample", "bi_reader"));

    static final DatasourceHandle MARIADB_HANDLE = new DatasourceHandle(5, DatabaseKind.MARIADB, ZoneId.of("UTC"),
            new ConnectionIdentity("maria.example", 3306, "sample", "bi_reader"));

    ApiException failure(DatasourceHandle handle, SQLException cause, Role role) throws SQLException {
        return failure(handle, cause, role, TABLE);
    }

    ApiException failure(DatasourceHandle handle, SQLException cause, Role role, Source source) throws SQLException {
        // doThrow: re-stubbing with when(...) would call the previous stub, which throws.
        doThrow(cause).when(pools).borrow(handle.id());
        try {
            executor.execute(handle, new RenderedSql("SELECT 1", List.of()), ONE_COLUMN, 1, TIMEOUT, role, source);
        } catch (ApiException e) {
            assertThat(e.getCause()).isSameAs(cause);
            return e;
        }
        throw new AssertionError("expected an ApiException");
    }

    @Test
    void queryFailedShowsEditorsAndAdminsTheSanitizedDatabaseTextAndCode() throws SQLException {
        for (Role role : List.of(Role.EDITOR, Role.ADMIN)) {
            ApiException e = failure(HANDLE, new SQLException(
                    "ERROR: relation \"sample.nope\" does not exist (jdbc:postgresql://db.example:5432/sample user bi_reader)",
                    "42P01"), role);

            assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
            assertThat(e.getMessage()).contains("relation \"sample.nope\" does not exist")
                    .doesNotContain("jdbc:", "db.example", "5432", "bi_reader");
            assertThat(e.details()).isEqualTo(new QueryFailedDetails("42P01"));
        }
    }

    @Test
    void queryFailedGivesViewersTheFixedTextAndNoCode() throws SQLException {
        ApiException e = failure(HANDLE, new SQLException("ERROR: relation \"sample.nope\" does not exist", "42P01"),
                Role.VIEWER);

        assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
        assertThat(e.getMessage()).isEqualTo("图表取数失败，请联系图表所有者");
        assertThat(e.details()).isNull();
    }

    @Test
    void mysqlQueryFailedCarriesTheErrorNumber() throws SQLException {
        ApiException e = failure(MYSQL_HANDLE,
                new SQLException("Table 'sample.nope' doesn't exist", "42S02", 1146), Role.EDITOR);

        assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
        assertThat(e.getMessage()).isEqualTo("Table 'sample.nope' doesn't exist");
        assertThat(e.details()).isEqualTo(new QueryFailedDetails("1146"));
    }

    @Test
    void aWriteRejectedByTheReadOnlyTransactionSaysSo() throws SQLException {
        ApiException pg = failure(HANDLE, new SQLException(
                "ERROR: cannot execute INSERT in a read-only transaction", "25006"), Role.EDITOR);
        ApiException mysql = failure(MYSQL_HANDLE, new SQLException(
                "Cannot execute statement in a READ ONLY transaction.", "25006", 1792), Role.ADMIN);
        ApiException viewer = failure(MYSQL_HANDLE, new SQLException(
                "Cannot execute statement in a READ ONLY transaction.", "25006", 1792), Role.VIEWER);

        assertThat(pg.code()).isEqualTo(ErrorCode.QUERY_FAILED);
        assertThat(pg.getMessage()).isEqualTo("只读模式下不允许写操作");
        assertThat(pg.details()).isEqualTo(new QueryFailedDetails("25006"));
        assertThat(mysql.code()).isEqualTo(ErrorCode.QUERY_FAILED);
        assertThat(mysql.getMessage()).isEqualTo("只读模式下不允许写操作");
        assertThat(mysql.details()).isEqualTo(new QueryFailedDetails("1792"));
        assertThat(viewer.getMessage()).isEqualTo("图表取数失败，请联系图表所有者");
    }

    @Test
    void aDatabaseErrorWithoutTextFallsBackToTheDefaultMessage() throws SQLException {
        ApiException e = failure(HANDLE, new SQLException(null, "XX000"), Role.EDITOR);

        assertThat(e.getMessage()).isEqualTo(ErrorCode.QUERY_FAILED.defaultMessage());
        assertThat(e.details()).isEqualTo(new QueryFailedDetails("XX000"));
    }

    // ---- SQL datasets: the text may quote the SQL, which only an ADMIN may see (#355) ------------

    static Stream<Arguments> sqlDatasetErrors() {
        return Stream.of(
                Arguments.of(HANDLE, new SQLException("ERROR: invalid input syntax for type integer: \"leak\"", "22P02"),
                        "22P02"),
                Arguments.of(HANDLE, new SQLException("ERROR: column \"leak\" does not exist", "42703"), "42703"),
                Arguments.of(HANDLE, new SQLException("ERROR: cannot execute leak in a read-only transaction", "25006"),
                        "25006"),
                Arguments.of(HANDLE, new SQLException(null, "XX000"), "XX000"),
                Arguments.of(MYSQL_HANDLE, new SQLException("DOUBLE value is out of range in 'leak'", "22003", 1690),
                        "1690"),
                Arguments.of(MYSQL_HANDLE, new SQLException("Cannot execute leak in a READ ONLY transaction.", "25006",
                        1792), "1792"),
                Arguments.of(MARIADB_HANDLE, new SQLException("(conn=5) Unknown column 'leak' in 'SELECT'", "42S22",
                        1054), "1054"),
                // A driver-side error has no number.
                Arguments.of(MARIADB_HANDLE, new SQLException("cannot convert 'leak'", "22018", 0), "22018"));
    }

    @ParameterizedTest
    @MethodSource("sqlDatasetErrors")
    void anEditorGetsOnlyTheCodeOfASqlDatasetsError(DatasourceHandle handle, SQLException cause, String dbCode)
            throws SQLException {
        // An unknown source counts as a SQL dataset.
        for (Source source : Arrays.asList(SQL_DATASET, null)) {
            ApiException e = failure(handle, cause, Role.EDITOR, source);

            assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
            assertThat(e.getMessage()).isEqualTo("SQL 数据集查询失败（数据库错误码 " + dbCode + "），请联系管理员处理");
            assertThat(e.details()).isEqualTo(new QueryFailedDetails(dbCode));
        }
    }

    @Test
    void aSqlDatasetsErrorWithoutCodeHasNoDetailsForAnEditor() throws SQLException {
        ApiException e = failure(HANDLE, new SQLException("something about 'leak'"), Role.EDITOR, SQL_DATASET);

        assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
        assertThat(e.getMessage()).isEqualTo("SQL 数据集查询失败，请联系管理员处理");
        assertThat(e.details()).isNull();
    }

    @Test
    void aSqlDatasetsErrorIsUnchangedForAdminsAndViewers() throws SQLException {
        SQLException cause = new SQLException("DOUBLE value is out of range in 'exp(leak)'", "22003", 1690);
        ApiException admin = failure(MYSQL_HANDLE, cause, Role.ADMIN, SQL_DATASET);
        ApiException readOnly = failure(MYSQL_HANDLE, new SQLException("READ ONLY", "25006", 1792), Role.ADMIN,
                SQL_DATASET);
        ApiException viewer = failure(MYSQL_HANDLE, cause, Role.VIEWER, SQL_DATASET);

        assertThat(admin.getMessage()).isEqualTo("DOUBLE value is out of range in 'exp(leak)'");
        assertThat(admin.details()).isEqualTo(new QueryFailedDetails("1690"));
        assertThat(readOnly.getMessage()).isEqualTo("只读模式下不允许写操作");
        assertThat(viewer.getMessage()).isEqualTo("图表取数失败，请联系图表所有者");
        assertThat(viewer.details()).isNull();
    }

    /** Only ADMIN endpoints pass a location today; an EDITOR must not get the line even if another one starts to. */
    @Test
    void theErrorsLineIsForAdminsOnly() throws SQLException {
        String userSql = "SELECT region\nFROM sample.regions";
        RenderedSql sql = new RenderedSql("SELECT * FROM (" + userSql + ") AS `t` LIMIT 101", List.of());
        SqlLocationContext location = SqlLocationContext.forWrapped(userSql, userSql, sql.sql());
        doThrow(new SQLException("error near 'leak' at line 2", "42000", 1064)).when(pools).borrow(4);

        assertThatThrownBy(() -> executor.executeDynamic(MYSQL_HANDLE, sql, 100, TIMEOUT, Role.ADMIN, SQL_DATASET, location))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.details()).isEqualTo(new QueryFailedDetails("1064", 2, null)));
        assertThatThrownBy(() -> executor.executeDynamic(MYSQL_HANDLE, sql, 100, TIMEOUT, Role.EDITOR, SQL_DATASET, location))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getMessage()).isEqualTo("SQL 数据集查询失败（数据库错误码 1064），请联系管理员处理");
                    assertThat(e.details()).isEqualTo(new QueryFailedDetails("1064"));
                });
    }

    @Test
    void timeoutsCarryTheConfiguredSecondsForEveryRole() throws SQLException {
        for (Role role : Role.values()) {
            ApiException pg = failure(HANDLE, new SQLException("canceling statement due to statement timeout", "57014"), role);
            ApiException mysql = failure(MYSQL_HANDLE, new SQLException(
                    "Query execution was interrupted, maximum statement execution time exceeded", "HY000", 3024), role);

            for (ApiException e : List.of(pg, mysql)) {
                assertThat(e.code()).isEqualTo(ErrorCode.QUERY_TIMEOUT);
                assertThat(e.getMessage()).isEqualTo("查询超时（5 秒），请缩小范围");
                assertThat(e.details()).isEqualTo(new QueryTimeoutDetails(5));
            }
        }
    }

    @Test
    void timeoutSecondsRoundUpAndAreAtLeastOne() {
        assertThat(ExecutionErrors.timeoutSeconds(Duration.ofMillis(300))).isEqualTo(1);
        assertThat(ExecutionErrors.timeoutSeconds(Duration.ofMillis(1001))).isEqualTo(2);
        assertThat(ExecutionErrors.timeoutSeconds(Duration.ofSeconds(30))).isEqualTo(30);
    }

    @Test
    void unavailableAndBusyKeepTheDefaultMessageEvenForAdmins() throws SQLException {
        ApiException lost = failure(HANDLE, new SQLException("Connection to db.example:5432 refused", "08001"), Role.ADMIN);
        ApiException mysqlLost = failure(MYSQL_HANDLE, new SQLException("Communications link failure", "08S01", 0),
                Role.ADMIN);
        ApiException serverGone = failure(HANDLE, new SQLException("terminating connection due to administrator command",
                "57P01"), Role.ADMIN);

        for (ApiException e : List.of(lost, mysqlLost, serverGone)) {
            assertThat(e.code()).isEqualTo(ErrorCode.DATASOURCE_UNAVAILABLE);
            assertThat(e.getMessage()).isEqualTo(ErrorCode.DATASOURCE_UNAVAILABLE.defaultMessage());
            assertThat(e.details()).isNull();
        }
    }

    @Test
    void mysqlPoolWaitIsQueryBusy() throws SQLException {
        ApiException e = failure(MYSQL_HANDLE, new SQLTransientConnectionException("ds-4 - Connection is not available"),
                Role.EDITOR);

        assertThat(e.code()).isEqualTo(ErrorCode.QUERY_BUSY);
        assertThat(e.getMessage()).isEqualTo(ErrorCode.QUERY_BUSY.defaultMessage());
    }

    // ---- the statement itself (PR #111 review: mutants that skipped these went unnoticed) ---------

    /** A pooled connection whose statements are mocks; the query's statement is {@link #query}. */
    static final class FakeConnection {
        final Connection connection = mock(Connection.class);
        final Statement settings = mock(Statement.class);
        final PreparedStatement timeZone = mock(PreparedStatement.class);
        final PreparedStatement query = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);

        FakeConnection(String sql, int rowsInDatabase) throws SQLException {
            when(connection.getAutoCommit()).thenReturn(false);
            when(connection.createStatement()).thenReturn(settings);
            when(connection.prepareStatement(anyString())).thenAnswer(
                    call -> call.getArgument(0).equals(sql) ? query : timeZone);
            when(query.executeQuery()).thenReturn(rs);
            ResultSetMetaData meta = mock(ResultSetMetaData.class);
            when(meta.getColumnCount()).thenReturn(1);
            when(rs.getMetaData()).thenReturn(meta);
            int[] read = {0};
            when(rs.next()).thenAnswer(call -> read[0]++ < rowsInDatabase);
        }
    }

    @Test
    void theStatementIsPreparedByTheReadOnlySessionWithMaxRowsOneOverTheLimit() throws SQLException {
        RenderedSql sql = new RenderedSql("SELECT \"region\" FROM \"sample\".\"regions\" WHERE \"region\" <> ?",
                List.of("x"));
        FakeConnection fake = new FakeConnection(sql.sql(), 5);
        when(pools.borrow(3)).thenReturn(fake.connection);
        ResultMapper mapper = mock(ResultMapper.class);
        when(mapper.read(any(), anyInt(), any(), any(), any())).thenReturn("华东");
        QueryExecutor withFakeRows = new QueryExecutor(pools, mapper);

        ExecutionResult result = withFakeRows.execute(HANDLE, sql, ONE_COLUMN, 2, TIMEOUT, Role.EDITOR, TABLE);

        assertThat(result.rows()).hasSize(2);
        assertThat(result.truncated()).isTrue();
        // ReadOnlySession.prepare: client-side timeout (server-side + 2 s) and fetch size (ADR-006 §3 step 3).
        verify(fake.query).setQueryTimeout(7);
        verify(fake.query).setFetchSize(ReadOnlySession.FETCH_SIZE);
        InOrder inOrder = inOrder(fake.settings, fake.query, fake.connection);
        inOrder.verify(fake.settings).execute("SET TRANSACTION READ ONLY");
        inOrder.verify(fake.query).setMaxRows(3);
        inOrder.verify(fake.query).setObject(1, "x");
        inOrder.verify(fake.query).executeQuery();
        inOrder.verify(fake.connection).rollback();
        verify(fake.query).close();
    }

    /** Only whether there is a row after the limit counts, not what is in it: it may hold a value that cannot be read. */
    @Test
    void theRowAfterTheLimitIsNotReadForASingleStatement() throws SQLException {
        RenderedSql sql = new RenderedSql("SELECT \"region\" FROM \"sample\".\"regions\"", List.of());
        FakeConnection fake = new FakeConnection(sql.sql(), 3);
        when(pools.borrow(3)).thenReturn(fake.connection);
        ResultMapper mapper = mock(ResultMapper.class);
        when(mapper.read(any(), anyInt(), any(), any(), any())).thenReturn("a", "b")
                .thenThrow(new SQLException("Zero date value prohibited"));

        ExecutionResult result = new QueryExecutor(pools, mapper).execute(HANDLE, sql, ONE_COLUMN, 2, TIMEOUT, Role.EDITOR,
                TABLE);

        assertThat(result).isEqualTo(new ExecutionResult(List.of(List.of("a"), List.of("b")), true));
    }

    @Test
    void maxRowsIsOneEvenForALimitOfZero() throws SQLException {
        RenderedSql sql = new RenderedSql("SELECT \"region\" FROM \"sample\".\"regions\"", List.of());
        FakeConnection fake = new FakeConnection(sql.sql(), 1);
        when(pools.borrow(3)).thenReturn(fake.connection);

        ExecutionResult result = executor.execute(HANDLE, sql, ONE_COLUMN, 0, TIMEOUT, Role.EDITOR, TABLE);

        assertThat(result.rows()).isEmpty();
        assertThat(result.truncated()).isTrue();
        verify(fake.query).setMaxRows(1);
        verify(fake.query).setQueryTimeout(7);
        verify(fake.query).setFetchSize(ReadOnlySession.FETCH_SIZE);
    }

    @Test
    void notFoundFromThePoolPassesThrough() throws SQLException {
        ApiException notFound = new ApiException(ErrorCode.NOT_FOUND);
        when(pools.borrow(3)).thenThrow(notFound);

        assertThatThrownBy(() -> executor.execute(HANDLE, new RenderedSql("SELECT 1", List.of()), ONE_COLUMN, 1, TIMEOUT, Role.EDITOR, TABLE))
                .isSameAs(notFound);
    }

    @Test
    void executeDynamicInfersColumnsAndHandlesZeroAndPositiveLimits() throws SQLException {
        RenderedSql sql = new RenderedSql("SELECT * FROM (SELECT region FROM \"sample\".\"regions\") AS \"t\" LIMIT 0",
                List.of());
        FakeConnection fake = new FakeConnection(sql.sql(), 3);
        ResultSetMetaData meta = fake.rs.getMetaData();
        when(meta.getColumnLabel(1)).thenReturn("region");
        when(meta.getColumnTypeName(1)).thenReturn("varchar");
        when(pools.borrow(3)).thenReturn(fake.connection);

        // limit = 0 (field inference): reads no rows, sets maxRows = 1 (never 0 = unlimited), truncated = false
        DynamicExecutionResult inferred = executor.executeDynamic(HANDLE, sql, 0, TIMEOUT, Role.ADMIN, SQL_DATASET, null);
        assertThat(inferred.columns()).hasSize(1);
        assertThat(inferred.columns().getFirst().columnName()).isEqualTo("region");
        assertThat(inferred.columns().getFirst().dataType()).isEqualTo(DataType.STRING);
        assertThat(inferred.rows()).isEmpty();
        assertThat(inferred.truncated()).isFalse();
        verify(fake.query).setMaxRows(1);

        // limit = 2 (dry-run): reads 2 rows, detects truncation on 3rd row, sets maxRows = 3
        FakeConnection fakeDry = new FakeConnection(sql.sql(), 3);
        ResultSetMetaData dryMeta = fakeDry.rs.getMetaData();
        when(dryMeta.getColumnLabel(1)).thenReturn("region");
        when(dryMeta.getColumnTypeName(1)).thenReturn("varchar");
        when(fakeDry.rs.getString(1)).thenReturn("华东", "华北");
        when(pools.borrow(3)).thenReturn(fakeDry.connection);

        DynamicExecutionResult dry = executor.executeDynamic(HANDLE, sql, 2, TIMEOUT, Role.ADMIN, SQL_DATASET, null);
        assertThat(dry.columns()).hasSize(1);
        assertThat(dry.rows()).containsExactly(List.of("华东"), List.of("华北"));
        assertThat(dry.truncated()).isTrue();
        verify(fakeDry.query).setMaxRows(3);
    }

    // ---- pivot tables: several statements, one connection, one snapshot, one timeout (架构 §2.6.5) ------------

    /** Statements "level 1", "level 2"... of 1 row dimension x 1 column dimension; each returns no rows unless told. */
    static final class FakePivot {
        final Connection connection = mock(Connection.class);
        final Statement settings = mock(Statement.class);
        final List<PivotStatement> statements;
        final List<ReportStatement> reportStatements;
        final List<Integer> columnCounts;
        final List<PreparedStatement> prepared = new ArrayList<>();
        final List<Integer> progress = new ArrayList<>();
        final Map<Integer, Integer> rows = new HashMap<>();
        final Map<Integer, SQLException> failures = new HashMap<>();
        /** What every number is, ranks and counts of long texts included. */
        Long cellNumber;
        long millisPerStatement;

        FakePivot(int measures) throws SQLException {
            this(measures, false);
        }

        FakePivot(int measures, boolean countLongTexts) throws SQLException {
            this(PivotMatcherTest.levels(1, 1, 10, measures, countLongTexts), List.of());
        }

        /** The statements of a report. */
        FakePivot(List<ReportLevel> levels) throws SQLException {
            this(List.of(), levels);
        }

        private FakePivot(List<PivotLevel> levels, List<ReportLevel> reportLevels) throws SQLException {
            statements = IntStream.range(0, levels.size()).mapToObj(i -> new PivotStatement(levels.get(i),
                    new RenderedSql("level " + (i + 1), List.of()))).toList();
            reportStatements = IntStream.range(0, reportLevels.size()).mapToObj(i -> new ReportStatement(
                    reportLevels.get(i), new RenderedSql("level " + (i + 1), List.of()))).toList();
            columnCounts = Stream.concat(levels.stream().map(l -> l.projection().outputs().size()),
                    reportLevels.stream().map(l -> l.projection().outputs().size())).toList();
            when(connection.getAutoCommit()).thenReturn(false);
            when(connection.createStatement()).thenReturn(settings);
            when(connection.prepareStatement(anyString())).thenAnswer(call -> {
                String sql = call.getArgument(0);
                return sql.startsWith("level ") ? prepare(Integer.parseInt(sql.substring(6))) : mock(PreparedStatement.class);
            });
        }

        private PreparedStatement prepare(int number) throws SQLException {
            PreparedStatement statement = mock(PreparedStatement.class);
            ResultSetMetaData meta = mock(ResultSetMetaData.class);
            when(meta.getColumnCount()).thenReturn(columnCounts.get(number - 1));
            ResultSet rs = mock(ResultSet.class);
            when(rs.getMetaData()).thenReturn(meta);
            int[] read = {0};
            when(rs.getObject(anyInt())).thenReturn(cellNumber);
            when(rs.next()).thenAnswer(call -> read[0]++ < rows.getOrDefault(number, 0));
            when(statement.executeQuery()).thenAnswer(call -> {
                Thread.sleep(millisPerStatement);
                if (failures.containsKey(number)) {
                    throw failures.get(number);
                }
                return rs;
            });
            prepared.add(statement);
            return statement;
        }
    }

    PivotRows runPivot(FakePivot fake, Duration timeout, Role role, Source source) throws SQLException {
        doReturn(fake.connection).when(pools).borrow(3);
        return executor.executePivot(HANDLE, fake.statements, timeout, role, source, fake.progress::add);
    }

    @Test
    void aPivotTableRunsAllStatementsInOneSnapshotOnOneConnection() throws SQLException {
        FakePivot fake = new FakePivot(1);
        fake.rows.put(4, 1);

        PivotRows result = runPivot(fake, TIMEOUT, Role.EDITOR, TABLE);

        assertThat(result).isEqualTo(new PivotRows(List.of(), false, List.of()));
        assertThat(fake.progress).containsExactly(1, 2, 3, 4, 0);
        verify(pools, times(1)).borrow(3);
        verify(fake.settings, times(1)).execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
        verify(fake.connection, times(1)).rollback();
        verify(fake.connection, times(1)).close();
        assertThat(fake.prepared).hasSize(4);
        // The column totals have their own limit: 200 columns.
        verify(fake.prepared.get(0)).setMaxRows(201);
        for (PreparedStatement statement : fake.prepared.subList(1, 4)) {
            verify(statement).setMaxRows(11);
        }
        for (PreparedStatement statement : fake.prepared) {
            verify(statement).close();
        }
    }

    @Test
    void eachStatementOfAPivotTableIsGivenOnlyTheTimeLeft() throws SQLException {
        FakePivot fake = new FakePivot(1);
        fake.millisPerStatement = 500;

        assertThatThrownBy(() -> runPivot(fake, Duration.ofMillis(1300), Role.VIEWER, SQL_DATASET))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.QUERY_TIMEOUT);
                    // The configured timeout, not what was left.
                    assertThat(e.getMessage()).isEqualTo("查询超时（2 秒），请缩小范围");
                    assertThat(e.details()).isEqualTo(new QueryTimeoutDetails(2));
                });

        // 1.3 and 0.8 seconds left, rounded up, + 2; none for the fourth, although each alone is fast enough.
        verify(fake.prepared.get(0)).setQueryTimeout(4);
        verify(fake.prepared.get(1)).setQueryTimeout(3);
        assertThat(fake.prepared).hasSizeLessThan(4);
        assertThat(fake.progress).last().isEqualTo(fake.prepared.size() + 1);
    }

    /** The database may let the last statement end late (架构 §2.6.5); the others are caught before the next one starts. */
    @Test
    void aPivotTableWhoseLastStatementEndsTooLateTimesOut() throws SQLException {
        FakePivot fake = new FakePivot(1);
        fake.millisPerStatement = 300;

        assertThatThrownBy(() -> runPivot(fake, Duration.ofMillis(1050), Role.EDITOR, TABLE))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.QUERY_TIMEOUT));

        assertThat(fake.progress).containsExactly(1, 2, 3, 4);
    }

    @Test
    void tooManyColumnsStopAPivotTableAfterTheFirstStatement() throws SQLException {
        FakePivot fake = new FakePivot(3);
        fake.rows.put(1, 67);

        assertThatThrownBy(() -> runPivot(fake, TIMEOUT, Role.VIEWER, SQL_DATASET))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.PIVOT_TOO_MANY_COLUMNS);
                    assertThat(e.getMessage()).isEqualTo("透视表的列超过 200 列，请把列维度移到行上，或缩小筛选范围");
                    assertThat(e.details()).isEqualTo(new PivotTooManyColumnsDetails(200));
                });

        assertThat(fake.prepared).hasSize(1);
        verify(fake.prepared.getFirst()).setMaxRows(67);
        assertThat(fake.progress).containsExactly(1);
        verify(fake.connection).rollback();
    }

    /** One long text may come back many times, so long texts are looked for before the columns are counted (架构 §2.6.5). */
    @Test
    void aLongTextStopsAPivotTableEvenWhenItLooksLikeTooManyColumns() throws SQLException {
        for (boolean asManyColumns : List.of(true, false)) {
            FakePivot fake = new FakePivot(3, true);
            int statement = asManyColumns ? 1 : 2;
            fake.cellNumber = 1L;
            fake.rows.put(statement, asManyColumns ? 67 : 1);

            assertThatThrownBy(() -> runPivot(fake, TIMEOUT, Role.VIEWER, SQL_DATASET))
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
                        assertThat(e.getMessage()).isEqualTo(ExecutionErrors.PIVOT_LONG_TEXT_MESSAGE);
                        assertThat(e.details()).isNull();
                    });

            assertThat(fake.prepared).hasSize(statement);
            assertThat(fake.progress).endsWith(statement);
        }
    }

    /** Whichever statement fails, its error is told like that of a single one (#355). */
    @Test
    void theErrorOfEveryStatementOfAPivotTableIsRedacted() throws SQLException {
        for (int number = 1; number <= 4; number++) {
            FakePivot fake = new FakePivot(1);
            fake.failures.put(number, new SQLException("ERROR: column \"leak\" does not exist", "42703"));

            assertThatThrownBy(() -> runPivot(fake, TIMEOUT, Role.EDITOR, SQL_DATASET))
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.getMessage()).isEqualTo("SQL 数据集查询失败（数据库错误码 42703），请联系管理员处理");
                        assertThat(e.details()).isEqualTo(new QueryFailedDetails("42703"));
                    });
            assertThatThrownBy(() -> runPivot(fake, TIMEOUT, Role.VIEWER, TABLE))
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.getMessage()).isEqualTo("图表取数失败，请联系图表所有者");
                        assertThat(e.details()).isNull();
                    });
            assertThatThrownBy(() -> runPivot(fake, TIMEOUT, Role.ADMIN, SQL_DATASET))
                    .isInstanceOf(ApiException.class).hasMessageContaining("leak");
            assertThat(fake.progress).endsWith(number);
        }
    }

    // ---- several statements for a report (架构 §2.6.7) ------------------------------------------------------------------

    /** A total, a total per region and a value that must be unique per region; at most 10 rows each. */
    private static FakePivot fakeReport() throws SQLException {
        List<ReportQuery.Measure> count = List.of(new ReportQuery.Measure("m", 1, Aggregation.COUNT));
        DatasetLookup.Dataset dataset = new DatasetLookup.Dataset(9, 3, DatasetKind.TABLE, "s", "t", null, List.of(
                new DatasetLookup.Field(1, "region", 1, DataType.INTEGER, false, "region", FieldRole.DIMENSION, null, false)));
        ReportQuery request = new ReportQuery(QueryEntry.REPORT_DATA, 9, List.of(), REPORT_GROUPS,
                List.of(new ReportQuery.Aggregates(List.of(), count), new ReportQuery.Aggregates(List.of("r"), count),
                        new ReportQuery.UniqueValue(List.of("r"), "cell", 1)), false);
        FakePivot fake = new FakePivot(ReportLevels.of(request, dataset.fields(),
                ReportLevels.base(request, dataset, new Source.Table("s", "t"), 10), false));
        fake.cellNumber = 1L;
        fake.rows.put(1, 1);
        return fake;
    }

    private static final List<ReportQuery.Group> REPORT_GROUPS = List.of(
            new ReportQuery.Group("r", 1, null, SortDirection.ASC));

    ReportRows runReport(FakePivot fake, Duration timeout, Role role, Source source) throws SQLException {
        doReturn(fake.connection).when(pools).borrow(3);
        return runReport(fake, timeout, new ReportTimeBudget(timeout), role, source);
    }

    ReportRows runReport(FakePivot fake, Duration timeout, ReportTimeBudget budget, Role role, Source source)
            throws SQLException {
        doReturn(fake.connection).when(pools).borrow(3);
        ReportProgress progress = new ReportProgress() {
            @Override
            public void running(int position, List<Integer> reads, RenderedSql sql) {
                assertThat(position).isZero();
                assertThat(reads).containsExactly(0);
                fake.progress.add(Integer.parseInt(sql.sql().substring(6)));
            }

            @Override
            public void matching(int position) {
                fake.progress.add(0);
            }

            @Override
            public void read(int position, ReportRows rows) {
                assertThat(fake.progress).endsWith(0);
            }
        };
        return executor.executeReport(HANDLE, List.of(new ReportSource(null, fake.reportStatements, REPORT_GROUPS, role,
                source)), List.of(), timeout, budget, progress).getFirst();
    }

    /** From the connection on, and also when it fails; the message is about the configured time all the same. */
    @Test
    void aReportOnlyHasWhatIsLeftOfItsBudget() throws SQLException {
        ReportTimeBudget budget = new ReportTimeBudget(TIMEOUT);
        budget.spend(Duration.ofMillis(3_500));
        FakePivot fake = fakeReport();
        fake.millisPerStatement = 700;
        fake.rows.put(2, 1);

        assertThatThrownBy(() -> runReport(fake, TIMEOUT, budget, Role.VIEWER, TABLE))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.QUERY_TIMEOUT);
                    assertThat(e.details()).isEqualTo(new QueryTimeoutDetails(5));
                });

        // 1.5 and 0.8 seconds left, rounded up, + 2; 0.1 for the third, which is late.
        verify(fake.prepared.get(0)).setQueryTimeout(4);
        verify(fake.prepared.get(1)).setQueryTimeout(3);
        verify(fake.settings).execute("SET LOCAL statement_timeout = 1500");
        assertThat(budget.remaining()).isZero();
        verify(fake.connection).rollback();
        verify(fake.connection).close();

        FakePivot next = fakeReport();
        assertThatThrownBy(() -> runReport(next, TIMEOUT, budget, Role.VIEWER, TABLE))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.QUERY_TIMEOUT));
        verify(pools, times(1)).borrow(3);
        verifyNoInteractions(next.connection);
    }

    @Test
    void aFailedReportHasUsedItsTimeToo() throws SQLException {
        ReportTimeBudget budget = new ReportTimeBudget(TIMEOUT);
        FakePivot fake = fakeReport();
        fake.millisPerStatement = 50;
        fake.failures.put(1, new SQLException("ERROR", "42703"));

        assertThatThrownBy(() -> runReport(fake, TIMEOUT, budget, Role.VIEWER, TABLE)).isInstanceOf(ApiException.class);

        assertThat(budget.remaining()).isPositive().isLessThanOrEqualTo(TIMEOUT.minusMillis(50));
    }

    @Test
    void aReportRunsAllStatementsInOneSnapshotOnOneConnection() throws SQLException {
        FakePivot fake = fakeReport();
        fake.rows.put(2, 1);
        fake.rows.put(3, 1);

        ReportRows result = runReport(fake, TIMEOUT, Role.EDITOR, TABLE);

        assertThat(result.levels()).extracting(l -> l.rows().size()).containsExactly(1, 1, 1);
        assertThat(result.groupValues().get("r")).containsExactly(1L);
        assertThat(fake.progress).containsExactly(1, 2, 3, 0);
        verify(pools, times(1)).borrow(3);
        verify(fake.settings, times(1)).execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
        verify(fake.connection, times(1)).rollback();
        verify(fake.connection, times(1)).close();
        assertThat(fake.prepared).hasSize(3);
        for (PreparedStatement statement : fake.prepared) {
            verify(statement).setMaxRows(11);
            verify(statement).close();
        }
    }

    @Test
    void theStatementsOfAReportShareOneTimeout() throws SQLException {
        FakePivot fake = fakeReport();
        fake.millisPerStatement = 700;

        assertThatThrownBy(() -> runReport(fake, Duration.ofMillis(1300), Role.VIEWER, SQL_DATASET))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.QUERY_TIMEOUT);
                    assertThat(e.details()).isEqualTo(new QueryTimeoutDetails(2));
                });

        // 1.3 and 0.6 seconds left, rounded up, + 2; none for the third.
        verify(fake.prepared.get(0)).setQueryTimeout(4);
        verify(fake.prepared.get(1)).setQueryTimeout(3);
        assertThat(fake.prepared).hasSize(2);
        assertThat(fake.progress).containsExactly(1, 2, 3);
    }

    @Test
    void aReportStopsAtTheFirstStatementWithTooManyRowsOrAValueThatIsNotUnique() throws SQLException {
        FakePivot tooMany = fakeReport();
        tooMany.rows.put(2, 11);
        assertThatThrownBy(() -> runReport(tooMany, TIMEOUT, Role.VIEWER, TABLE)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.details()).isEqualTo(new QueryRowsLimitDetails(10)));
        assertThat(tooMany.prepared).hasSize(2);
        assertThat(tooMany.progress).containsExactly(1, 2);
        verify(tooMany.connection).rollback();

        FakePivot notUnique = fakeReport();
        notUnique.rows.put(2, 1);
        notUnique.rows.put(3, 2);
        assertThatThrownBy(() -> runReport(notUnique, TIMEOUT, Role.VIEWER, TABLE)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.details()).isEqualTo(new ValueNotUniqueDetails("cell")));
        assertThat(notUnique.progress).containsExactly(1, 2, 3);
    }

    @Test
    void levelsOfAReportThatDoNotFitAreAboutNoStatementInParticular() throws SQLException {
        FakePivot fake = fakeReport();
        fake.rows.put(2, 1);

        assertThatThrownBy(() -> runReport(fake, TIMEOUT, Role.VIEWER, TABLE)).isInstanceOf(ApiException.class)
                .hasMessage("查询期间数据发生了变化，小计对不上，请重试");
        assertThat(fake.progress).containsExactly(1, 2, 3, 0);
    }

    @Test
    void theErrorOfEveryStatementOfAReportIsRedacted() throws SQLException {
        for (int number = 1; number <= 3; number++) {
            FakePivot fake = fakeReport();
            fake.failures.put(number, new SQLException("ERROR: column \"leak\" does not exist", "42703"));

            for (Source source : List.of(TABLE, SQL_DATASET)) {
                assertThatThrownBy(() -> runReport(fake, TIMEOUT, Role.VIEWER, source))
                        .isInstanceOfSatisfying(ApiException.class, e -> {
                            assertThat(e.getMessage()).isEqualTo("报表取数失败，请联系报表所有者");
                            assertThat(e.details()).isNull();
                        });
            }
            assertThatThrownBy(() -> runReport(fake, TIMEOUT, Role.EDITOR, SQL_DATASET)).isInstanceOf(ApiException.class)
                    .hasMessage("SQL 数据集查询失败（数据库错误码 42703），请联系管理员处理");
            assertThatThrownBy(() -> runReport(fake, TIMEOUT, Role.ADMIN, SQL_DATASET)).isInstanceOf(ApiException.class)
                    .hasMessageContaining("leak");
            assertThat(fake.progress).endsWith(number);
        }
    }
}
