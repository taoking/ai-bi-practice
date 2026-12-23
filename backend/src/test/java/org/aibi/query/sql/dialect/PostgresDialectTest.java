package org.aibi.query.sql.dialect;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;

import org.aibi.common.error.ErrorCode;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.sql.ast.OrderItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

class PostgresDialectTest {

    final Dialect pg = PostgresDialect.INSTANCE;

    @Test
    void forKindPicksTheDialect() {
        assertThat(Dialect.forKind(DatabaseKind.POSTGRESQL)).isSameAs(pg);
        assertThat(pg.kind()).isEqualTo(DatabaseKind.POSTGRESQL);
    }

    // ---- identifiers (ADR-003 rule 2) ----------------------------------------------------------

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
            "region                  | \"region\"",
            "Region                  | \"Region\"",
            "select                  | \"select\"",
            "备注 note                | \"备注 note\"",
            "a\"b                    | \"a\"\"b\"",
            "\"                      | \"\"\"\"",
            "x\"; DROP TABLE y; --   | \"x\"\"; DROP TABLE y; --\"",
            "it's                    | \"it's\"",
            "`back`                  | \"`back`\"",
            "why?                    | \"why?\""})
    void identifiersAreDoubleQuotedWithQuotesDoubled(String identifier, String quoted) {
        assertThat(pg.quoteIdentifier(identifier)).isEqualTo(quoted);
    }

    @Test
    void emptyAndNulIdentifiersAreRejected() {
        assertThatThrownBy(() -> pg.quoteIdentifier("")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> pg.quoteIdentifier("a\0b")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> pg.quoteIdentifier(null)).isInstanceOf(NullPointerException.class);
    }

    // ---- limit, booleans, nulls last -----------------------------------------------------------

    @Test
    void limitIsALiteralRowCount() {
        assertThat(pg.renderLimit(101)).isEqualTo("LIMIT 101");
        assertThat(pg.renderLimit(0)).isEqualTo("LIMIT 0");
        assertThatThrownBy(() -> pg.renderLimit(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void booleans() {
        assertThat(pg.renderBoolean(true)).isEqualTo("TRUE");
        assertThat(pg.renderBoolean(false)).isEqualTo("FALSE");
    }

    @Test
    void nullsSortLastInBothDirections() {
        assertThat(pg.renderNullsLast("\"a\"", OrderItem.Direction.ASC)).isEqualTo("\"a\" ASC NULLS LAST");
        assertThat(pg.renderNullsLast("SUM(\"a\")", OrderItem.Direction.DESC)).isEqualTo("SUM(\"a\") DESC NULLS LAST");
        assertThat(pg.renderGroupedNullsLast("date_trunc('week', CAST(\"a\" AS timestamp))::date", OrderItem.Direction.ASC))
                .isEqualTo("date_trunc('week', CAST(\"a\" AS timestamp))::date ASC NULLS LAST");
    }

    @Test
    void capabilities() {
        assertThat(pg.capabilities()).isEqualTo(new DialectCapabilities(true, true, false));
    }

    // ---- contains (ADR-003 rule 5) -------------------------------------------------------------

    @Test
    void containsLowersBothSidesWithAnEscapeClause() {
        assertThat(pg.renderContainsIgnoreCase("\"product_name\""))
                .isEqualTo("LOWER(\"product_name\") LIKE LOWER(?) ESCAPE '!'");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
            "mouse        | %mouse%",
            "50%          | %50!%%",
            "snake_case   | %snake!_case%",
            "!            | %!!%",
            "!%           | %!!!%%",
            "a!_b         | %a!!!_b%",
            "C:\\data     | %C:\\data%",
            "~~           | %%",
            "' OR 1=1 --  | %' OR 1=1 --%"})
    void containsPatternEscapesWildcardsAndTheEscapeCharacter(String text, String pattern) {
        assertThat(pg.containsPattern(text)).isEqualTo(pattern);
    }

    // ---- time buckets (US-23, ADR-003 rule 7) --------------------------------------------------

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
            "DAY     | date_trunc('day', CAST(\"order_date\" AS timestamp))::date",
            "WEEK    | date_trunc('week', CAST(\"order_date\" AS timestamp))::date",
            "MONTH   | date_trunc('month', CAST(\"order_date\" AS timestamp))::date",
            "QUARTER | date_trunc('quarter', CAST(\"order_date\" AS timestamp))::date",
            "YEAR    | date_trunc('year', CAST(\"order_date\" AS timestamp))::date"})
    void timeBucketsTruncateToADate(TimeGrain grain, String sql) {
        assertThat(pg.renderTimeBucket("\"order_date\"", grain)).contains(" THEN " + sql + " WHEN ");
    }

    @ParameterizedTest
    @EnumSource(TimeGrain.class)
    void timeBucketsOnlyWrapTheRenderedExpression(TimeGrain grain) {
        String sql = pg.renderTimeBucket("\"a\"\"b\"", grain);

        assertThat(sql).contains(", CAST(\"a\"\"b\" AS timestamp))").doesNotContain("?").doesNotContain(";");
        assertThatThrownBy(() -> pg.renderTimeBucket(null, grain)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> pg.renderTimeBucket("\"x\"", null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void mapErrorClassifiesLikeTheConnectionErrorsThenQueryFailed() {
        assertThat(pg.mapError(new SQLException("canceling statement due to statement timeout", "57014")))
                .isEqualTo(ErrorCode.QUERY_TIMEOUT);
        assertThat(pg.mapError(new SQLException("terminating connection", "57P01")))
                .isEqualTo(ErrorCode.DATASOURCE_UNAVAILABLE);
        assertThat(pg.mapError(new SQLTransientConnectionException("ds-1 - Connection is not available")))
                .isEqualTo(ErrorCode.QUERY_BUSY);
        assertThat(pg.mapError(new SQLException("column \"x\" does not exist", "42703")))
                .isEqualTo(ErrorCode.QUERY_FAILED);
        assertThat(pg.mapError(new SQLException("no state"))).isEqualTo(ErrorCode.QUERY_FAILED);
    }
}
