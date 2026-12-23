package org.aibi.query.sql.dialect;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;

import org.aibi.common.error.ErrorCode;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.sql.ast.OrderItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

class MysqlDialectTest {

    final Dialect mysql = MysqlDialect.INSTANCE;

    @Test
    void forKindPicksTheDialect() {
        assertThat(Dialect.forKind(DatabaseKind.MYSQL)).isSameAs(mysql);
        assertThat(mysql.kind()).isEqualTo(DatabaseKind.MYSQL);
    }

    // ---- identifiers (ADR-003 rule 2) ----------------------------------------------------------

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
            "region                  | `region`",
            "Region                  | `Region`",
            "select                  | `select`",
            "备注 note                | `备注 note`",
            "a`b                     | `a``b`",
            "`                       | ````",
            "x`; DROP TABLE y; --    | `x``; DROP TABLE y; --`",
            "it's                    | `it's`",
            "\"dq\"                  | `\"dq\"`",
            "a\\b                    | `a\\b`",
            "why?                    | `why?`"})
    void identifiersAreBacktickQuotedWithBackticksDoubled(String identifier, String quoted) {
        assertThat(mysql.quoteIdentifier(identifier)).isEqualTo(quoted);
    }

    @Test
    void emptyAndNulIdentifiersAreRejected() {
        assertThatThrownBy(() -> mysql.quoteIdentifier("")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> mysql.quoteIdentifier("a\0b")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> mysql.quoteIdentifier(null)).isInstanceOf(NullPointerException.class);
    }

    // ---- limit, booleans, nulls last (ADR-003 rule 6) ------------------------------------------

    @Test
    void limitIsALiteralRowCount() {
        assertThat(mysql.renderLimit(101)).isEqualTo("LIMIT 101");
        assertThat(mysql.renderLimit(0)).isEqualTo("LIMIT 0");
        assertThatThrownBy(() -> mysql.renderLimit(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void booleans() {
        assertThat(mysql.renderBoolean(true)).isEqualTo("TRUE");
        assertThat(mysql.renderBoolean(false)).isEqualTo("FALSE");
    }

    @Test
    void nullsSortLastThroughAnIsNullKeyInBothDirections() {
        assertThat(mysql.renderNullsLast("`a`", OrderItem.Direction.ASC)).isEqualTo("`a` IS NULL, `a` ASC");
        assertThat(mysql.renderNullsLast("AVG(`a`)", OrderItem.Direction.DESC)).isEqualTo("AVG(`a`) IS NULL, AVG(`a`) DESC");
    }

    /** ONLY_FULL_GROUP_BY rejects {@code DATE(`a`) IS NULL} when grouped by {@code DATE(`a`)} (1055, #97). */
    @Test
    void groupedExpressionsTakeTheNullFlagThroughAnyValue() {
        assertThat(mysql.renderGroupedNullsLast("DATE(`a`)", OrderItem.Direction.ASC))
                .isEqualTo("ANY_VALUE(DATE(`a`)) IS NULL, DATE(`a`) ASC");
        assertThat(mysql.renderGroupedNullsLast("MAKEDATE(YEAR(`a`), 1)", OrderItem.Direction.DESC))
                .isEqualTo("ANY_VALUE(MAKEDATE(YEAR(`a`), 1)) IS NULL, MAKEDATE(YEAR(`a`), 1) DESC");
    }

    @Test
    void capabilities() {
        assertThat(mysql.capabilities()).isEqualTo(new DialectCapabilities(false, false, true));
    }

    // ---- contains (ADR-003 rule 5) -------------------------------------------------------------

    @Test
    void containsLowersBothSidesWithAnEscapeClause() {
        assertThat(mysql.renderContainsIgnoreCase("`product_name`"))
                .isEqualTo("LOWER(`product_name`) LIKE LOWER(?) ESCAPE '!'");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
            "mouse        | %mouse%",
            "50%          | %50!%%",
            "snake_case   | %snake!_case%",
            "!            | %!!%",
            "a!_b         | %a!!!_b%",
            "C:\\data     | %C:\\data%",
            "`            | %`%",
            "' OR 1=1 --  | %' OR 1=1 --%"})
    void containsPatternEscapesWildcardsAndTheEscapeCharacter(String text, String pattern) {
        assertThat(mysql.containsPattern(text)).isEqualTo(pattern);
    }

    // ---- errors (ADR-006 §3) -------------------------------------------------------------------

    @Test
    void mapErrorFollowsAdr006() {
        assertThat(mysql.mapError(new SQLException("maximum statement execution time exceeded", "HY000", 3024)))
                .isEqualTo(ErrorCode.QUERY_TIMEOUT);
        assertThat(mysql.mapError(new SQLException("Query execution was interrupted", "70100", 1317)))
                .isEqualTo(ErrorCode.QUERY_TIMEOUT);
        assertThat(mysql.mapError(new SQLException("wrapped", new SQLTimeoutException("Statement cancelled due to timeout"))))
                .isEqualTo(ErrorCode.QUERY_TIMEOUT);
        assertThat(mysql.mapError(new SQLException("Communications link failure", "08S01")))
                .isEqualTo(ErrorCode.DATASOURCE_UNAVAILABLE);
        assertThat(mysql.mapError(new SQLTransientConnectionException("ds-1 - Connection is not available")))
                .isEqualTo(ErrorCode.QUERY_BUSY);
        assertThat(mysql.mapError(new SQLException("Cannot execute statement in a READ ONLY transaction.", "25006", 1792)))
                .isEqualTo(ErrorCode.QUERY_FAILED);
        assertThat(mysql.mapError(new SQLException("Table 'sample.x' doesn't exist", "42S02", 1146)))
                .isEqualTo(ErrorCode.QUERY_FAILED);
        assertThat(mysql.mapError(new SQLException("no state"))).isEqualTo(ErrorCode.QUERY_FAILED);
    }

    // ---- time buckets (US-23, ADR-003 rule 7) --------------------------------------------------

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
            "DAY     | DATE(`d`)",
            "WEEK    | DATE_SUB(DATE(`d`), INTERVAL WEEKDAY(`d`) DAY)",
            "MONTH   | CAST(DATE_FORMAT(`d`, '%Y-%m-01') AS DATE)",
            "QUARTER | DATE_ADD(MAKEDATE(YEAR(`d`), 1), INTERVAL (QUARTER(`d`) - 1) QUARTER)",
            "YEAR    | MAKEDATE(YEAR(`d`), 1)"})
    void timeBucketsTruncateToADate(TimeGrain grain, String sql) {
        assertThat(mysql.renderTimeBucket("`d`", grain)).isEqualTo(sql);
    }

    @ParameterizedTest
    @EnumSource(TimeGrain.class)
    void timeBucketsOnlyWrapTheRenderedExpression(TimeGrain grain) {
        String sql = mysql.renderTimeBucket("`a``b`", grain);

        assertThat(sql).contains("`a``b`").doesNotContain("?").doesNotContain(";");
        assertThatThrownBy(() -> mysql.renderTimeBucket(null, grain)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> mysql.renderTimeBucket("`x`", null)).isInstanceOf(NullPointerException.class);
    }
}
