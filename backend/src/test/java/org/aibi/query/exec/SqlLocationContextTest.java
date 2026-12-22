package org.aibi.query.exec;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.time.Duration;
import java.time.ZoneId;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.Role;
import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.query.ir.Source;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;

/** Unit tests for {@link SqlLocationContext} and {@link ExecutionErrors} line/position mapping (PRD US-34). */
class SqlLocationContextTest {

    static final DatasourceHandle PG = new DatasourceHandle(1, DatabaseKind.POSTGRESQL, ZoneId.of("UTC"),
            new ConnectionIdentity("db.example", 5432, "sample", "bi_reader"));
    static final DatasourceHandle MYSQL = new DatasourceHandle(2, DatabaseKind.MYSQL, ZoneId.of("UTC"),
            new ConnectionIdentity("db.example", 3306, "sample", "bi_reader"));

    @Test
    void mapsPgPositionBackToRawSqlLineAndPositionIncludingLeadingNewlines() {
        String raw = "\nSELECT region,\n  bad_col\nFROM \"sample\".\"regions\";";
        String trimmed = "SELECT region,\n  bad_col\nFROM \"sample\".\"regions\"";
        String wrapped = "SELECT * FROM (" + trimmed + ") AS \"t\" LIMIT 101";

        SqlLocationContext ctx = SqlLocationContext.forWrapped(raw, trimmed, wrapped);
        assertThat(ctx).isNotNull();

        int wrappedBadColPos = wrapped.indexOf("bad_col") + 1; // 1-based PG position
        int rawBadColPos = raw.indexOf("bad_col") + 1;
        // raw has leading '\n' -> line 1 empty, line 2 "SELECT region,", line 3 "  bad_col"
        int[] mapped = ctx.mapPgPosition(wrappedBadColPos);
        assertThat(mapped).containsExactly(3, rawBadColPos);

        // Position outside the user subquery returns null
        assertThat(ctx.mapPgPosition(1)).isNull();
        assertThat(ctx.mapPgPosition(wrapped.length())).isNull();
    }

    @Test
    void mariaDbReadOnlyAndTimeout() {
        var maria = new DatasourceHandle(3, DatabaseKind.MARIADB, ZoneId.of("UTC"), MYSQL.identity());
        var timeout = Duration.ofSeconds(5);
        var table = new Source.Table("sample", "regions");
        var denied = ExecutionErrors.of(new SQLException("write", "25006", 1792), maria, table, Role.EDITOR,
                timeout, null);
        assertThat(denied.code()).isEqualTo(ErrorCode.QUERY_FAILED);
        assertThat(denied.getMessage()).isEqualTo(ExecutionErrors.READ_ONLY_MESSAGE);
        assertThat(denied.details()).isEqualTo(new QueryFailedDetails("1792"));
        var expired = ExecutionErrors.of(new SQLException("timeout", "70100", 1969), maria, table, Role.EDITOR,
                timeout, null);
        assertThat(expired.code()).isEqualTo(ErrorCode.QUERY_TIMEOUT);
        assertThat(expired.details()).isEqualTo(new QueryTimeoutDetails(5));
    }

    @Test
    void mapsMysqlLineNumberAndExtractsFromSqlException() {
        assertLineMapped(MYSQL);
        assertLineMapped(new DatasourceHandle(3, DatabaseKind.MARIADB, ZoneId.of("UTC"), MYSQL.identity()));
    }

    void assertLineMapped(DatasourceHandle handle) {
        String raw = "\n\nSELECT bad_col\nFROM sales_orders";
        String trimmed = "SELECT bad_col\nFROM sales_orders";
        String wrapped = "SELECT * FROM (" + trimmed + ") AS `t` LIMIT 101";

        SqlLocationContext ctx = SqlLocationContext.forWrapped(raw, trimmed, wrapped);
        assertThat(ctx).isNotNull();

        SQLException ex = new SQLException("You have an error in your SQL syntax near 'FROM' at line 2", "42000", 1064);
        ApiException api = ExecutionErrors.of(ex, handle, null, Role.ADMIN, Duration.ofSeconds(10), ctx);

        assertThat(api.code()).isEqualTo(ErrorCode.QUERY_FAILED);
        // 2 leading newlines + line 2 in trimmed = line 4 in raw
        assertThat(api.details()).isEqualTo(new QueryFailedDetails("1064", 4, null));

        // VIEWER never sees details
        ApiException viewer = ExecutionErrors.of(ex, handle, null, Role.VIEWER, Duration.ofSeconds(10), ctx);
        assertThat(viewer.details()).isNull();
    }

    @Test
    void extractsPgPositionFromPsqlExceptionServerErrorMessage() {
        String raw = "SELECT nope FROM \"sample\".\"regions\"";
        String wrapped = "SELECT * FROM (" + raw + ") AS \"t\" LIMIT 101";
        SqlLocationContext ctx = SqlLocationContext.forWrapped(raw, raw, wrapped);

        int wrappedPos = wrapped.indexOf("nope") + 1;
        // PostgreSQL wire format for ServerErrorMessage: 'S' severity, 'C' SQLSTATE, 'M' message, 'P' position, '\0' separated.
        ServerErrorMessage serverMsg = new ServerErrorMessage(
                "SERROR\0C42703\0Mcolumn \"nope\" does not exist\0P" + wrappedPos + "\0");
        PSQLException psqlEx = new PSQLException(serverMsg);

        ApiException api = ExecutionErrors.of(psqlEx, PG, null, Role.ADMIN, Duration.ofSeconds(10), ctx);

        assertThat(api.code()).isEqualTo(ErrorCode.QUERY_FAILED);
        assertThat(api.details()).isEqualTo(new QueryFailedDetails("42703", 1, raw.indexOf("nope") + 1));
    }
}
