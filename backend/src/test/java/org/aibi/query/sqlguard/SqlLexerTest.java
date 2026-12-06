package org.aibi.query.sqlguard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.List;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.datasource.api.DatabaseKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Unit tests for Layer 1 {@link SqlLexer} (ADR-006 §4.2). */
class SqlLexerTest {

    @Test
    void scansValidPostgresTokens() {
        List<SqlLexer.Token> tokens = SqlLexer.scan(
                "SELECT \"备注 note\", 'it''s', 'a--b', '/* x */', 123, 1.5, .5, 1., 2.5e-3, a || b, x::int "
                        + "FROM public.orders WHERE a <= 1 AND b >= 2 AND c <> 3 AND d != 4",
                DatabaseKind.POSTGRESQL);

        assertThat(tokens).isNotEmpty();
        assertThat(tokens.stream().map(SqlLexer.Token::text)).contains("||", "::", "<=", ">=", "<>", "!=", "'it''s'", "\"备注 note\"");
    }

    @Test
    void scansValidMysqlTokensIncludingDollarInString() {
        List<SqlLexer.Token> tokens = SqlLexer.scan(
                "SELECT `备注 note`, '$100', 'Route E', '#FF0000' FROM `sales`.`orders` WHERE a != 0",
                DatabaseKind.MYSQL);

        assertThat(tokens).isNotEmpty();
        assertThat(tokens.stream().map(SqlLexer.Token::text)).contains("`备注 note`", "'$100'", "`sales`", "`orders`");
    }

    @Test
    void tracksExactLineAndColumnAcrossNewlinesAndCrlf() {
        ApiException lf = assertUnsupported("SELECT 1\n  FROM public.t\n    WHERE a = ?", DatabaseKind.POSTGRESQL);
        SqlNotAllowedDetails d1 = (SqlNotAllowedDetails) lf.details();
        assertThat(d1.line()).isEqualTo(3);
        assertThat(d1.column()).isEqualTo(15);

        ApiException crlf = assertUnsupported("SELECT 1\r\n  # comment", DatabaseKind.MYSQL);
        SqlNotAllowedDetails d2 = (SqlNotAllowedDetails) crlf.details();
        assertThat(d2.line()).isEqualTo(2);
        assertThat(d2.column()).isEqualTo(3);

        ApiException multiLineString = assertUnsupported("SELECT 'line1\nline2?'", DatabaseKind.POSTGRESQL);
        SqlNotAllowedDetails d3 = (SqlNotAllowedDetails) multiLineString.details();
        assertThat(d3.line()).isEqualTo(2);
        assertThat(d3.column()).isEqualTo(6);
    }

    @Test
    void rejectsSemicolonAsMultipleStatementsWithLocation() {
        ApiException ex = catchThrowableOfType(ApiException.class,
                () -> SqlLexer.scan("SELECT 1;\nSELECT 2", DatabaseKind.POSTGRESQL));
        assertThat(ex).isNotNull();
        assertThat(ex.code()).isEqualTo(ErrorCode.SQL_NOT_ALLOWED);
        SqlNotAllowedDetails details = (SqlNotAllowedDetails) ex.details();
        assertThat(details.reason()).isEqualTo(SqlNotAllowedReason.MULTIPLE_STATEMENTS);
        assertThat(details.line()).isEqualTo(1);
        assertThat(details.column()).isEqualTo(9);
    }

    @Test
    void allowsSemicolonInsideStringLiteral() {
        List<SqlLexer.Token> tokens = SqlLexer.scan("SELECT 'a;b' FROM public.t", DatabaseKind.POSTGRESQL);
        assertThat(tokens.stream().map(SqlLexer.Token::text)).contains("'a;b'");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT ?",
            "SELECT 'why?'",
            "SELECT \"a?b\"",
            "SELECT $1",
            "SELECT $$x$$",
            "SELECT $a1$x$a1$",
            "SELECT '$100'",
            "SELECT \"$a\"",
            "SELECT -- comment",
            "SELECT 1--1",
            "SELECT /* block */",
            "SELECT 1 */ 2",
            "SELECT # hash",
            "SELECT E'x'",
            "SELECT e'x'",
            "SELECT B'1'",
            "SELECT X'41'",
            "SELECT U&'x'",
            "SELECT q'[x]'",
            "SELECT R'x'",
            "SELECT RB'x'",
            "SELECT 1'x'",
            "SELECT \"a\"'x'",
            "SELECT '\\'",
            "SELECT 'a\\b'",
            "SELECT \"a\\b\"",
            "SELECT \"\"",
            "SELECT \"a\"\"b\"",
            "SELECT \"unterminated",
            "SELECT 'unterminated",
            "SELECT `backtick`",
            "SELECT 0x1F",
            "SELECT 1_000",
            "SELECT 1e",
            "SELECT 1e+",
            "SELECT 1e+a",
            "SELECT a->'b'",
            "SELECT a->>'b'",
            "SELECT a <=> b",
            "SELECT a << 1",
            "SELECT a >> 1",
            "SELECT a => 1",
            "SELECT a ::: int",
            "SELECT a ||| b",
            "SELECT :param",
            "SELECT @var",
            "SELECT a[0]",
            "SELECT {fn now()}",
            "SELECT a & b",
            "SELECT a | b",
            "SELECT a ^ b",
            "SELECT ~a",
            "SELECT !a",
            "SELECT\u00A01",
            "SELECT\u30001",
            "SELECT\f1",
            "SELECT\u000B1",
            "SELECT 'a\u0000b'",
            "SELECT \"a\nb\"",
            "SELECT 金额"
    })
    void rejectsDisallowedPostgresSyntax(String sql) {
        assertUnsupported(sql, DatabaseKind.POSTGRESQL);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT ?",
            "SELECT 'why?'",
            "SELECT `a?b`",
            "SELECT $1",
            "SELECT \"double_quoted\"",
            "SELECT ``",
            "SELECT `a``b`",
            "SELECT `a\\b`",
            "SELECT `unterminated",
            "SELECT 'a' || 'b'",
            "SELECT '1'::int",
            "SELECT N'x'",
            "SELECT _utf8mb4'x'",
            "SELECT X'41'",
            "SELECT B'1'",
            "SELECT a := 1",
            "SELECT a <=> b",
            "SELECT 1 # comment",
            "SELECT 1 /*!, sleep(1) */",
            "SELECT 1 --1"
    })
    void rejectsDisallowedMysqlSyntax(String sql) {
        assertUnsupported(sql, DatabaseKind.MYSQL);
    }

    private static ApiException assertUnsupported(String sql, DatabaseKind kind) {
        ApiException ex = catchThrowableOfType(ApiException.class, () -> SqlLexer.scan(sql, kind));
        assertThat(ex).as("Expected unsupported syntax for [%s] (%s)", sql, kind).isNotNull();
        assertThat(ex.code()).isEqualTo(ErrorCode.SQL_NOT_ALLOWED);
        assertThat(ex.details()).isInstanceOf(SqlNotAllowedDetails.class);
        SqlNotAllowedDetails details = (SqlNotAllowedDetails) ex.details();
        assertThat(details.reason()).isEqualTo(SqlNotAllowedReason.UNSUPPORTED_SYNTAX);
        assertThat(details.line()).isNotNull().isGreaterThanOrEqualTo(1);
        assertThat(details.column()).isNotNull().isGreaterThanOrEqualTo(1);
        return ex;
    }
}
