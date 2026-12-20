package org.aibi.query.sqlguard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.io.IOException;
import java.io.Reader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.datasource.api.DatabaseKind;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.json.JsonMapper;

/**
 * Contract, preprocessing, encapsulation, and AST edge-case tests for {@link SqlGuard}.
 */
class SqlGuardTest {

    private static final Path CONTRACT = Path.of("..", "docs", "03-设计", "openapi.yaml");

    private final SqlGuard guard = new SqlGuard();
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    @SuppressWarnings("unchecked")
    void sqlNotAllowedReasonMatchesOpenApiContractInOrder() throws IOException {
        LoaderOptions options = new LoaderOptions();
        options.setCodePointLimit(20 * 1024 * 1024);
        List<String> contractReasons;
        try (Reader reader = Files.newBufferedReader(CONTRACT)) {
            Map<String, Object> root = new Yaml(options).load(reader);
            Map<String, Object> components = (Map<String, Object>) root.get("components");
            Map<String, Object> schemas = (Map<String, Object>) components.get("schemas");
            Map<String, Object> reasonSchema = (Map<String, Object>) schemas.get("SqlNotAllowedReason");
            contractReasons = (List<String>) reasonSchema.get("enum");
        }

        List<String> actual = Arrays.stream(SqlNotAllowedReason.values()).map(Enum::name).toList();
        assertThat(actual).isEqualTo(contractReasons);
    }

    @Test
    void detailsSerializeWithoutNullFields() {
        String unsupportedJson = json.writeValueAsString(SqlNotAllowedDetails.unsupportedSyntax(2, 5));
        assertThat(unsupportedJson).isEqualTo("{\"reason\":\"UNSUPPORTED_SYNTAX\",\"line\":2,\"column\":5}");

        String fnJson = json.writeValueAsString(SqlNotAllowedDetails.functionNotAllowed("pg_sleep"));
        assertThat(fnJson).isEqualTo("{\"reason\":\"FUNCTION_NOT_ALLOWED\",\"function\":\"pg_sleep\"}");

        String sysJson = json.writeValueAsString(SqlNotAllowedDetails.of(SqlNotAllowedReason.SYSTEM_SCHEMA_FORBIDDEN));
        assertThat(sysJson).isEqualTo("{\"reason\":\"SYSTEM_SCHEMA_FORBIDDEN\"}");

        String parseJson = json.writeValueAsString(new SqlParseErrorDetails(3, 4));
        assertThat(parseJson).isEqualTo("{\"line\":3,\"column\":4}");
    }

    @Test
    void validatedSqlConstructorIsPackagePrivateAndClassIsFinal() {
        assertThat(Modifier.isFinal(ValidatedSql.class.getModifiers())).isTrue();
        Constructor<?>[] constructors = ValidatedSql.class.getDeclaredConstructors();
        assertThat(constructors).hasSize(1);
        int mods = constructors[0].getModifiers();
        assertThat(Modifier.isPublic(mods)).isFalse();
        assertThat(Modifier.isProtected(mods)).isFalse();
        assertThat(Modifier.isPrivate(mods)).isFalse();
    }

    @Test
    void stripsLeadingTrailingWhitespaceAndSingleTrailingSemicolon() {
        ValidatedSql v1 = guard.validate("  \n\tSELECT 1 AS a FROM public.orders ; \n ", DatabaseKind.POSTGRESQL);
        assertThat(v1.sql()).isEqualTo("SELECT 1 AS a FROM public.orders");
        assertThat(v1.kind()).isEqualTo(DatabaseKind.POSTGRESQL);

        ValidatedSql v2 = guard.validate("SELECT 1 AS a FROM public.orders", DatabaseKind.POSTGRESQL);
        assertThat(v1).isEqualTo(v2);
        assertThat(v1.hashCode()).isEqualTo(v2.hashCode());
    }

    @Test
    void enforcesMaxSqlLengthBoundary() {
        String prefix = "SELECT '";
        String suffix = "' AS s FROM public.orders";
        int paddingLen = SqlGuard.MAX_SQL_LENGTH - prefix.length() - suffix.length();
        String exact20000 = prefix + "a".repeat(paddingLen) + suffix;
        assertThat(exact20000).hasSize(SqlGuard.MAX_SQL_LENGTH);

        ValidatedSql ok = guard.validate(exact20000, DatabaseKind.POSTGRESQL);
        assertThat(ok.sql()).hasSize(SqlGuard.MAX_SQL_LENGTH);

        String tooLong = exact20000 + " ";
        assertThat(tooLong).hasSize(SqlGuard.MAX_SQL_LENGTH + 1);
        ApiException ex = catchThrowableOfType(ApiException.class,
                () -> guard.validate(tooLong, DatabaseKind.POSTGRESQL));
        assertThat(ex).isNotNull();
        assertThat(ex.code()).isEqualTo(ErrorCode.SQL_NOT_ALLOWED);
        assertThat(((SqlNotAllowedDetails) ex.details()).reason()).isEqualTo(SqlNotAllowedReason.TOO_LONG);
    }

    @Test
    void rejectsEmptyOrWhitespaceOnlyOrSingleSemicolonAsParseError() {
        for (String empty : List.of("", "   ", "\n\t  ", ";", " ; ")) {
            ApiException ex = catchThrowableOfType(ApiException.class,
                    () -> guard.validate(empty, DatabaseKind.POSTGRESQL));
            assertThat(ex).as("Expected SQL_PARSE_ERROR for [%s]", empty).isNotNull();
            assertThat(ex.code()).isEqualTo(ErrorCode.SQL_PARSE_ERROR);
        }
    }

    @Test
    void reportsParseErrorWithAccurateLineAndColumnPreservingLeadingBlankLines() {
        String sql = "\nSELECT\n  1 +\n  FROM public.orders";
        ApiException ex = catchThrowableOfType(ApiException.class,
                () -> guard.validate(sql, DatabaseKind.POSTGRESQL));
        assertThat(ex).isNotNull();
        assertThat(ex.code()).isEqualTo(ErrorCode.SQL_PARSE_ERROR);
        assertThat(ex.details()).isInstanceOf(SqlParseErrorDetails.class);
        SqlParseErrorDetails details = (SqlParseErrorDetails) ex.details();
        assertThat(details.line()).isEqualTo(4);
        assertThat(details.column()).isEqualTo(3);
        assertThat(ex.getCause()).isNull();
    }

    @Test
    void parseErrorOmitsParserCauseAndNeverLeaksSqlLiteralsInMessage() {
        String sentinel = "SECRET_CUSTOMER_PHONE_13800138000";
        String sql = "SELECT '" + sentinel + "' + FROM public.orders";

        ApiException ex = catchThrowableOfType(ApiException.class,
                () -> guard.validate(sql, DatabaseKind.POSTGRESQL));

        assertThat(ex).isNotNull();
        assertThat(ex.code()).isEqualTo(ErrorCode.SQL_PARSE_ERROR);
        // CR-004: JSQLParserException must not be attached as cause, preventing SQL token/literal leaks at DEBUG level.
        assertThat(ex.getCause()).isNull();
        assertThat(ex.getMessage())
                .startsWith("SQL 解析失败")
                .doesNotContain(sentinel)
                .doesNotContain("SELECT")
                .doesNotContain("public.orders");
        assertThat(ex.details()).isInstanceOf(SqlParseErrorDetails.class);
        SqlParseErrorDetails details = (SqlParseErrorDetails) ex.details();
        assertThat(details.line()).isEqualTo(1);
        assertThat(details.column()).isGreaterThan(0);
    }

    @Test
    void preservesLeadingBlankLinesForLexerErrorLocation() {
        String sql = "\n  SELECT ?";
        ApiException ex = catchThrowableOfType(ApiException.class,
                () -> guard.validate(sql, DatabaseKind.POSTGRESQL));
        assertThat(ex).isNotNull();
        assertThat(ex.code()).isEqualTo(ErrorCode.SQL_NOT_ALLOWED);
        SqlNotAllowedDetails details = (SqlNotAllowedDetails) ex.details();
        assertThat(details.reason()).isEqualTo(SqlNotAllowedReason.UNSUPPORTED_SYNTAX);
        assertThat(details.line()).isEqualTo(2);
        assertThat(details.column()).isEqualTo(10);
    }

    @Test
    void cteDoesNotExemptSystemSchemaTableWithSameName() {
        ApiException ex = catchThrowableOfType(ApiException.class, () -> guard.validate(
                "WITH pg_settings AS (SELECT 1 AS a) SELECT * FROM pg_catalog.pg_settings",
                DatabaseKind.POSTGRESQL));
        assertThat(ex).isNotNull();
        assertThat(ex.code()).isEqualTo(ErrorCode.SQL_NOT_ALLOWED);
        assertThat(((SqlNotAllowedDetails) ex.details()).reason()).isEqualTo(SqlNotAllowedReason.SYSTEM_SCHEMA_FORBIDDEN);
    }

    @Test
    void pgQuotedCteMatchingIsCaseSensitiveWhileUnquotedFoldsToLowercase() {
        assertThat(guard.validate("WITH MyCte AS (SELECT 1 AS a) SELECT a FROM mycte", DatabaseKind.POSTGRESQL)).isNotNull();
        assertThat(guard.validate("WITH \"MyCte\" AS (SELECT 1 AS a) SELECT a FROM \"MyCte\"", DatabaseKind.POSTGRESQL)).isNotNull();

        ApiException ex = catchThrowableOfType(ApiException.class, () -> guard.validate(
                "WITH \"MyCte\" AS (SELECT 1 AS a) SELECT a FROM mycte",
                DatabaseKind.POSTGRESQL));
        assertThat(ex).isNotNull();
        assertThat(((SqlNotAllowedDetails) ex.details()).reason()).isEqualTo(SqlNotAllowedReason.TABLE_SCHEMA_REQUIRED);
    }

    @Test
    void rejectsForbiddenStatementsNodesAndClausesInSubqueries() {
        assertNotAllowed("VALUES (1, 2)", DatabaseKind.POSTGRESQL, SqlNotAllowedReason.NOT_SELECT);
        assertNotAllowed("TABLE public.orders", DatabaseKind.POSTGRESQL, SqlNotAllowedReason.NOT_SELECT);
        assertNotAllowed("SELECT * FROM (SELECT * FROM public.orders FOR UPDATE) t",
                DatabaseKind.POSTGRESQL, SqlNotAllowedReason.FORBIDDEN_CLAUSE);
        assertNotAllowed("SELECT * FROM public.orders FOR UPDATE NOWAIT",
                DatabaseKind.POSTGRESQL, SqlNotAllowedReason.FORBIDDEN_CLAUSE);
        assertNotAllowed("SELECT * FROM public.orders FOR UPDATE SKIP LOCKED",
                DatabaseKind.POSTGRESQL, SqlNotAllowedReason.FORBIDDEN_CLAUSE);
        assertNotAllowed("SELECT * FROM orders UNION SELECT * FROM orders FOR SHARE",
                DatabaseKind.MYSQL, SqlNotAllowedReason.FORBIDDEN_CLAUSE);
        assertNotAllowed("SELECT * FROM db.public.orders",
                DatabaseKind.POSTGRESQL, SqlNotAllowedReason.FORBIDDEN_NODE);
        assertNotAllowed("SELECT * FROM mydb.pg_catalog.pg_settings",
                DatabaseKind.POSTGRESQL, SqlNotAllowedReason.SYSTEM_SCHEMA_FORBIDDEN);
        assertNotAllowed("SELECT * FROM public.orders MINUS SELECT * FROM public.orders",
                DatabaseKind.POSTGRESQL, SqlNotAllowedReason.FORBIDDEN_NODE);
        assertNotAllowed("SELECT SAFE_CAST(a AS INT) FROM public.orders",
                DatabaseKind.POSTGRESQL, SqlNotAllowedReason.FORBIDDEN_NODE);
        assertNotAllowed("SELECT * EXCEPT (secret) FROM public.orders",
                DatabaseKind.POSTGRESQL, SqlNotAllowedReason.FORBIDDEN_NODE);
        // LOCK IN SHARE MODE inside a string literal must still be allowed
        assertThat(guard.validate("SELECT 'LOCK IN SHARE MODE' AS txt FROM orders", DatabaseKind.MYSQL)).isNotNull();
    }

    @Test
    void enforcesAllTableColumnsAndFunctionExtraClausesAndCastTypes() throws Exception {
        // AllTableColumns subclass check must be reachable (not shadowed by AllColumns)
        var ps = (net.sf.jsqlparser.statement.select.PlainSelect)
                net.sf.jsqlparser.parser.CCJSqlParserUtil.parse("SELECT o.* FROM public.orders o");
        var allTableCols = (net.sf.jsqlparser.statement.select.AllTableColumns) ps.getSelectItems().get(0).getExpression();
        allTableCols.setReturningReferenceType(net.sf.jsqlparser.statement.ReturningReferenceType.NEW);
        ApiException returningEx = catchThrowableOfType(ApiException.class,
                () -> NodeWhitelist.validateStatement(ps, DatabaseKind.POSTGRESQL));
        assertThat(returningEx).isNotNull();
        assertThat(((SqlNotAllowedDetails) returningEx.details()).reason()).isEqualTo(SqlNotAllowedReason.FORBIDDEN_NODE);

        // Function with extraKeyword / chainedParameters / havingClause / limit rejected
        var fnPs = (net.sf.jsqlparser.statement.select.PlainSelect)
                net.sf.jsqlparser.parser.CCJSqlParserUtil.parse("SELECT lower(name) FROM public.orders");
        var fn = (net.sf.jsqlparser.expression.Function) fnPs.getSelectItems().get(0).getExpression();
        fn.setExtraKeyword("IGNORE");
        ApiException extraKwEx = catchThrowableOfType(ApiException.class,
                () -> NodeWhitelist.validateStatement(fnPs, DatabaseKind.POSTGRESQL));
        assertThat(extraKwEx).isNotNull();
        assertThat(((SqlNotAllowedDetails) extraKwEx.details()).reason()).isEqualTo(SqlNotAllowedReason.FORBIDDEN_NODE);

        // MySQL group_concat SEPARATOR with non-string expression (e.g. BINARY separator(1)) rejected
        assertNotAllowed("SELECT group_concat(BINARY separator(1)) FROM orders",
                DatabaseKind.MYSQL, SqlNotAllowedReason.FORBIDDEN_NODE);
        // Legitimate MySQL group_concat SEPARATOR literal remains allowed
        assertThat(guard.validate("SELECT group_concat(name ORDER BY id SEPARATOR ',') FROM orders",
                DatabaseKind.MYSQL)).isNotNull();

        // Legitimate CAST precision/scale remains allowed
        assertThat(guard.validate(
                "SELECT CAST(a AS VARCHAR(20)), CAST(b AS DECIMAL(10, 2)), CAST(c AS TIMESTAMP(6) WITH TIME ZONE), d::numeric(10, 2) FROM public.orders",
                DatabaseKind.POSTGRESQL)).isNotNull();
    }

    @Test
    void enforcesWithRecursiveMultiCteWithoutForwardReference() {
        // Multi-CTE WITH RECURSIVE where second CTE is recursive: allowed
        assertThat(guard.validate(
                "WITH RECURSIVE a AS (SELECT 1 AS n), b AS (SELECT 1 AS n UNION ALL SELECT n + 1 FROM b WHERE n < 5) SELECT * FROM b",
                DatabaseKind.POSTGRESQL)).isNotNull();

        // Forward reference in WITH RECURSIVE (a referencing b before b is defined): rejected on PG
        assertNotAllowed(
                "WITH RECURSIVE a AS (SELECT * FROM b), b AS (SELECT 1 AS n) SELECT * FROM a",
                DatabaseKind.POSTGRESQL, SqlNotAllowedReason.TABLE_SCHEMA_REQUIRED);
    }

    @Test
    void niladicSessionFunctionsRejectedBareButAllowedWhenQuotedOrTableQualified() {
        for (String bare : List.of("CURRENT_USER", "SESSION_USER", "CURRENT_CATALOG", "CURRENT_SCHEMA", "CURRENT_ROLE", "USER")) {
            ApiException ex = catchThrowableOfType(ApiException.class,
                    () -> guard.validate("SELECT " + bare + " FROM public.orders", DatabaseKind.POSTGRESQL));
            assertThat(ex).as("Expected PG bare %s to be rejected", bare).isNotNull();
            assertThat(ex.code()).isEqualTo(ErrorCode.SQL_NOT_ALLOWED);
            SqlNotAllowedDetails d = (SqlNotAllowedDetails) ex.details();
            assertThat(d.reason()).isEqualTo(SqlNotAllowedReason.FUNCTION_NOT_ALLOWED);
            assertThat(d.function()).isEqualTo(bare.toLowerCase());
        }
        // Quoted or table-qualified column names remain allowed
        assertThat(guard.validate("SELECT \"current_user\", \"user\", o.current_schema FROM public.orders o",
                DatabaseKind.POSTGRESQL)).isNotNull();
        // MySQL bare `user` can be a normal column name; `CURRENT_USER` is rejected
        assertThat(guard.validate("SELECT user, `current_user`, o.current_schema FROM orders o",
                DatabaseKind.MYSQL)).isNotNull();
    }

    private void assertNotAllowed(String sql, DatabaseKind kind, SqlNotAllowedReason expectedReason) {
        ApiException ex = catchThrowableOfType(ApiException.class, () -> guard.validate(sql, kind));
        assertThat(ex).as("Expected %s for [%s]", expectedReason, sql).isNotNull();
        assertThat(ex.code()).isEqualTo(ErrorCode.SQL_NOT_ALLOWED);
        assertThat(((SqlNotAllowedDetails) ex.details()).reason()).isEqualTo(expectedReason);
    }
}
