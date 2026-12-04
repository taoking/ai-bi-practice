package org.aibi.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.pool.DatasourcePoolRegistry;
import org.aibi.query.exec.QueryTimeoutDetails;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.Source;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.request.RowLimits;
import org.aibi.query.result.QueryResult;
import org.aibi.support.SampleMysql;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Row limits and timeouts as configured (PRD US-25, US-26, US-14): the {@code BI_*} variables reach the pipeline
 * through application.yml, a slow preview is canceled on the server after the configured 2 seconds, and a full pool
 * gives {@code QUERY_BUSY}. PG and MySQL each (US-15).
 */
@SpringBootTest(properties = {"BI_QUERY_TIMEOUT_SECONDS=2", "BI_QUERY_MAX_ROWS=500", "BI_POOL_MAX_SIZE=1",
        "BI_POOL_CONNECTION_TIMEOUT_MS=500"})
@Import(TestcontainersConfig.class)
class QueryLimitsIT {

    /** The sample's slow view (US-18): one row {@code (1, 'slow')} after sleeping about 5 seconds. */
    static final Source.Table SLOW_VIEW = new Source.Table("sample", "slow_view");
    static final Projection.Detail SLOW_VIEW_COLUMNS = new Projection.Detail(
            List.of(ColumnRef.of("id", DataType.INTEGER), ColumnRef.of("label", DataType.STRING)));

    enum Db {
        PG, MYSQL
    }

    static Long pg;
    static Long mysql;

    @Autowired
    QueryService queries;

    @Autowired
    QueryProperties properties;

    @Autowired
    DatasourcePoolRegistry pools;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

    @BeforeEach
    void datasources() {
        if (pg == null) {
            pg = save("t140-pg", "POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER,
                    SamplePg.READER_PASSWORD);
            mysql = save("t140-mysql", "MYSQL", SampleMysql.host(), SampleMysql.port(), SampleMysql.DATABASE,
                    SampleMysql.READER, SampleMysql.READER_PASSWORD);
        }
    }

    long save(String name, String type, String host, int port, String database, String username, String password) {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), now(), now())
                RETURNING id""")
                .params(name, type, host, port, database, username, cipher.encrypt(password),
                        TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    static long id(Db db) {
        return db == Db.PG ? pg : mysql;
    }

    static QueryContext ctx(QueryEntry entry) {
        return new QueryContext(1, Role.EDITOR, entry);
    }

    /** The slow view as a table preview builds it: every column, no sort, the preview's row count. */
    static QueryIr slowViewPreview(Db db) {
        return new QueryIr(id(db), SLOW_VIEW, SLOW_VIEW_COLUMNS, Condition.none(), List.of(),
                RowLimits.defaultFor(QueryEntry.TABLE_PREVIEW));
    }

    // ---- configuration (架构 §4.1) -----------------------------------------------------------------

    @Test
    void theVariablesReachTheQuerySettings() {
        assertThat(properties.timeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(properties.maxRows()).isEqualTo(500);
    }

    // ---- row limits (US-25) ------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Db.class)
    void aLimitAboveTheConfiguredMaximumDoesNotReachTheDatabase(Db db) {
        QueryIr tooMany = new QueryIr(id(db), new Source.Table("sample", "sales_orders"),
                new Projection.Detail(List.of(ColumnRef.of("order_id", DataType.INTEGER))), Condition.none(), List.of(),
                501);
        QueryIr atMost = new QueryIr(id(db), tooMany.source(), tooMany.projection(), Condition.none(), List.of(), 500);

        assertThatThrownBy(() -> queries.run(tooMany, ctx(QueryEntry.CHART_DATA))).isInstanceOf(IllegalStateException.class);
        QueryResult result = queries.run(atMost, ctx(QueryEntry.CHART_DATA));
        assertThat(result.rowCount()).isEqualTo(500);
        assertThat(result.truncated()).isTrue();
        assertThat(result.limit()).isEqualTo(500);
    }

    // ---- timeout (US-26) ---------------------------------------------------------------------------

    /**
     * PRD US-26: with {@code BI_QUERY_TIMEOUT_SECONDS=2}, previewing the slow view returns 504 after about 2
     * seconds, and the statement no longer runs on the server. The statement must be seen running first, so the
     * last assertion cannot pass because the probe misses it.
     */
    @ParameterizedTest
    @EnumSource(Db.class)
    void previewingTheSlowViewTimesOutAfterTheConfiguredSecondsAndIsCanceledOnTheServer(Db db) throws Exception {
        // Warm the pool, so connecting does not count towards the 2 seconds.
        queries.run(new QueryIr(id(db), new Source.Table("sample", "regions"),
                new Projection.Detail(List.of(ColumnRef.of("region_code", DataType.STRING))), Condition.none(),
                List.of(), 1), ctx(QueryEntry.TABLE_PREVIEW));

        long started = System.nanoTime();
        CompletableFuture<Throwable> outcome = CompletableFuture.supplyAsync(() -> {
            try {
                queries.run(slowViewPreview(db), ctx(QueryEntry.TABLE_PREVIEW));
                return null;
            } catch (Throwable t) {
                return t;
            }
        });
        assertThat(waitUntilRunning(db, Duration.ofSeconds(2))).as("slow view seen running").isTrue();
        Throwable failure = outcome.get(10, TimeUnit.SECONDS);
        Duration took = Duration.ofNanos(System.nanoTime() - started);

        assertThat(failure).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo(ErrorCode.QUERY_TIMEOUT);
            assertThat(e.code().status()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
            assertThat(e.getMessage()).isEqualTo("查询超时（2 秒），请缩小范围");
            assertThat(e.details()).isEqualTo(new QueryTimeoutDetails(2));
        });
        // About 2 seconds: not the 5 of the view, nor the client-side backstop of 2 + 2.
        assertThat(took).isBetween(Duration.ofMillis(1900), Duration.ofMillis(3500));
        assertThat(running(db)).isZero();
    }

    // ---- pool wait (US-14, US-26) ------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Db.class)
    void noFreeConnectionWithinTheWaitIsQueryBusy(Db db) throws SQLException {
        QueryIr regions = new QueryIr(id(db), new Source.Table("sample", "regions"),
                new Projection.Detail(List.of(ColumnRef.of("region_code", DataType.STRING))), Condition.none(),
                List.of(), 1);

        try (Connection held = pools.borrow(id(db))) {
            long started = System.nanoTime();
            assertThatThrownBy(() -> queries.run(regions, ctx(QueryEntry.TABLE_PREVIEW)))
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.code()).isEqualTo(ErrorCode.QUERY_BUSY);
                        assertThat(e.code().status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                        assertThat(e.getMessage()).isEqualTo(ErrorCode.QUERY_BUSY.defaultMessage());
                    });
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(450));
            assertThat(held.isClosed()).isFalse();
        }
        // The connection is back: the next query runs.
        assertThat(queries.run(regions, ctx(QueryEntry.TABLE_PREVIEW)).rowCount()).isEqualTo(1);
    }

    // ---- helpers -----------------------------------------------------------------------------------

    boolean waitUntilRunning(Db db, Duration within) throws SQLException, InterruptedException {
        long deadline = System.nanoTime() + within.toNanos();
        while (System.nanoTime() < deadline) {
            if (running(db) > 0) {
                return true;
            }
            Thread.sleep(50);
        }
        return false;
    }

    /** Statements on the slow view other than this probe, seen by the superuser. */
    static long running(Db db) throws SQLException {
        String probe = db == Db.PG
                ? "SELECT count(*) FROM pg_stat_activity WHERE state = 'active' AND pid <> pg_backend_pid()"
                        + " AND query LIKE '%slow_view%'"
                : "SELECT count(*) FROM information_schema.PROCESSLIST WHERE COMMAND = 'Query' AND ID <> CONNECTION_ID()"
                        + " AND INFO LIKE '%slow_view%'";
        try (Connection c = db == Db.PG ? SamplePg.raw(SamplePg.SUPERUSER, SamplePg.SUPERUSER_PASSWORD)
                : SampleMysql.raw(SampleMysql.SUPERUSER, SampleMysql.SUPERUSER_PASSWORD);
                Statement s = c.createStatement(); ResultSet rs = s.executeQuery(probe)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
