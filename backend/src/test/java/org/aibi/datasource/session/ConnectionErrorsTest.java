package org.aibi.datasource.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;

import org.aibi.common.error.ErrorCode;
import org.aibi.datasource.api.ConnectionFailureReason;
import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** 架构 §2.7.3: connect-time classification, execution-time classification and message cleaning. */
class ConnectionErrorsTest {

    private static final DatabaseKind PG = DatabaseKind.POSTGRESQL;

    @Test
    void classifiesConnectFailuresBySqlState() {
        assertThat(ConnectionErrors.classifyConnect(new SQLException("x", "28P01"), PG))
                .isEqualTo(ConnectionFailureReason.AUTH_FAILED);
        assertThat(ConnectionErrors.classifyConnect(new SQLException("x", "28000"), PG))
                .isEqualTo(ConnectionFailureReason.AUTH_FAILED);
        assertThat(ConnectionErrors.classifyConnect(new SQLException("x", "3D000"), PG))
                .isEqualTo(ConnectionFailureReason.DATABASE_NOT_FOUND);
        assertThat(ConnectionErrors.classifyConnect(new SQLException("refused", "08001", new ConnectException()), PG))
                .isEqualTo(ConnectionFailureReason.HOST_UNREACHABLE);
        assertThat(ConnectionErrors.classifyConnect(new SQLException("unknown", "08001", new UnknownHostException("h")), PG))
                .isEqualTo(ConnectionFailureReason.HOST_UNREACHABLE);
        assertThat(ConnectionErrors.classifyConnect(new SQLException("x", "08006"), PG))
                .isEqualTo(ConnectionFailureReason.HOST_UNREACHABLE);
        assertThat(ConnectionErrors.classifyConnect(new SQLException("too many connections", "53300"), PG))
                .isEqualTo(ConnectionFailureReason.OTHER);
        assertThat(ConnectionErrors.classifyConnect(new SQLException("no state"), PG))
                .isEqualTo(ConnectionFailureReason.OTHER);
    }

    @Test
    void timeoutWinsOverTheSqlState() {
        SQLException connectTimeout = new SQLException("attempt failed", "08001", new SocketTimeoutException("connect timed out"));
        assertThat(ConnectionErrors.classifyConnect(connectTimeout, PG)).isEqualTo(ConnectionFailureReason.TIMEOUT);

        // The login timeout carries no cause; the caller's clock decides.
        SQLException loginTimeout = new SQLException("Connection attempt timed out.", "08001");
        assertThat(ConnectionErrors.classifyConnect(loginTimeout, PG, false)).isEqualTo(ConnectionFailureReason.HOST_UNREACHABLE);
        assertThat(ConnectionErrors.classifyConnect(loginTimeout, PG, true)).isEqualTo(ConnectionFailureReason.TIMEOUT);
    }

    @Test
    void poolWaitWithoutDriverErrorIsQueryBusy() {
        SQLException busy = new SQLTransientConnectionException("ds-1 - Connection is not available, request timed out after 5000ms");

        assertThat(ConnectionErrors.classifyExecution(busy, PG)).contains(ErrorCode.QUERY_BUSY);
        assertThat(ErrorCode.QUERY_BUSY.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void poolWaitCausedByAConnectFailureIsDatasourceUnavailable() {
        SQLException cause = new SQLException("refused", "08001");
        SQLException viaCause = new SQLTransientConnectionException("not available", "08001", cause);
        SQLException viaNext = new SQLTransientConnectionException("not available");
        viaNext.setNextException(cause);

        assertThat(ConnectionErrors.classifyExecution(viaCause, PG)).contains(ErrorCode.DATASOURCE_UNAVAILABLE);
        assertThat(ConnectionErrors.classifyExecution(viaNext, PG)).contains(ErrorCode.DATASOURCE_UNAVAILABLE);
    }

    @Test
    void classifiesExecutionFailures() {
        assertThat(ConnectionErrors.classifyExecution(new SQLException("canceling statement", "57014"), PG))
                .contains(ErrorCode.QUERY_TIMEOUT);
        assertThat(ConnectionErrors.classifyExecution(new SQLException("io", "08006"), PG))
                .contains(ErrorCode.DATASOURCE_UNAVAILABLE);
        assertThat(ConnectionErrors.classifyExecution(new SQLException("shutdown", "57P01"), PG))
                .contains(ErrorCode.DATASOURCE_UNAVAILABLE);
        // Query errors are the query module's: read-only rejection, syntax, permissions.
        assertThat(ConnectionErrors.classifyExecution(new SQLException("read-only", "25006"), PG)).isEmpty();
        assertThat(ConnectionErrors.classifyExecution(new SQLException("syntax", "42601"), PG)).isEmpty();
        assertThat(ConnectionErrors.classifyExecution(new SQLException("none"), PG)).isEmpty();
    }

    @Test
    void sanitizeRemovesUrlsSecretsHostPortAndUser() {
        ConnectionIdentity identity = new ConnectionIdentity("db.internal", 6543, "sales", "bi_reader");
        String raw = "FATAL at jdbc:postgresql://db.internal:6543/sales?password=hunter2 for user \"bi_reader\";"
                + " Connection to db.internal:6543 refused, password = 's3cr et' pwd=abc, database \"sales\"";

        String clean = ConnectionErrors.sanitize(raw, identity);

        assertThat(clean).doesNotContain("jdbc:", "db.internal", "6543", "bi_reader", "hunter2", "s3cr et", "abc")
                .contains("***", "sales");
    }

    @Test
    void sanitizeKeepsLongerTokensThatOnlyContainTheValues() {
        ConnectionIdentity identity = new ConnectionIdentity("db", 543, "sales", "bi");

        String clean = ConnectionErrors.sanitize("table bi_stats in db2 has 5432 rows", identity);

        assertThat(clean).isEqualTo("table bi_stats in db2 has 5432 rows");
    }

    @Test
    void sanitizeTruncatesAndHandlesNull() {
        assertThat(ConnectionErrors.sanitize("x".repeat(5000), null)).hasSize(ConnectionErrors.MAX_MESSAGE_LENGTH);
        assertThat(ConnectionErrors.sanitize(null, null)).isEmpty();
    }

    @Test
    void mysqlArrivesInSprint2() {
        assertThatThrownBy(() -> ConnectionErrors.classifyConnect(new SQLException(), DatabaseKind.MYSQL))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
