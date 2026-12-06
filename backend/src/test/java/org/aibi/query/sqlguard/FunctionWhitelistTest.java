package org.aibi.query.sqlguard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.List;
import java.util.Set;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.datasource.api.DatabaseKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Verifies every whitelisted function passes for its dialect and every high-risk function in the
 * ADR-006 §4.7 reference list (plus bypass variants) is rejected with {@code FUNCTION_NOT_ALLOWED}.
 */
class FunctionWhitelistTest {

    private final SqlGuard guard = new SqlGuard();

    @Test
    void whitelistMatchesAdr006Counts() {
        assertThat(FunctionWhitelist.COMMON_FUNCTIONS).hasSize(62);
        assertThat(FunctionWhitelist.POSTGRES_ONLY_FUNCTIONS).hasSize(18);
        assertThat(FunctionWhitelist.MYSQL_ONLY_FUNCTIONS).hasSize(37);
        assertThat(FunctionWhitelist.allowedFunctions(DatabaseKind.POSTGRESQL)).hasSize(80);
        assertThat(FunctionWhitelist.allowedFunctions(DatabaseKind.MYSQL)).hasSize(99);
    }

    @Test
    void everyPostgresWhitelistedFunctionPassesSqlGuard() {
        for (String fn : FunctionWhitelist.allowedFunctions(DatabaseKind.POSTGRESQL)) {
            String sql = sampleCallFor(fn, DatabaseKind.POSTGRESQL);
            ValidatedSql validated = guard.validate(sql, DatabaseKind.POSTGRESQL);
            assertThat(validated.kind()).isEqualTo(DatabaseKind.POSTGRESQL);
        }
    }

    @Test
    void everyMysqlWhitelistedFunctionPassesSqlGuard() {
        for (String fn : FunctionWhitelist.allowedFunctions(DatabaseKind.MYSQL)) {
            String sql = sampleCallFor(fn, DatabaseKind.MYSQL);
            ValidatedSql validated = guard.validate(sql, DatabaseKind.MYSQL);
            assertThat(validated.kind()).isEqualTo(DatabaseKind.MYSQL);
        }
    }

    @Test
    void crossDialectFunctionsAreRejectedOnOppositeDialect() {
        for (String pgOnly : FunctionWhitelist.POSTGRES_ONLY_FUNCTIONS) {
            String sql = sampleCallFor(pgOnly, DatabaseKind.MYSQL);
            assertFunctionDenied(sql, DatabaseKind.MYSQL, pgOnly);
        }
        for (String mysqlOnly : FunctionWhitelist.MYSQL_ONLY_FUNCTIONS) {
            String sql = sampleCallFor(mysqlOnly, DatabaseKind.POSTGRESQL);
            assertFunctionDenied(sql, DatabaseKind.POSTGRESQL, mysqlOnly);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "pg_read_file", "pg_read_binary_file", "pg_stat_file",
            "pg_ls_dir", "pg_ls_logdir", "pg_ls_waldir", "pg_ls_tmpdir",
            "pg_sleep", "pg_sleep_for", "pg_sleep_until",
            "pg_file_write", "pg_file_sync", "pg_file_rename", "pg_file_unlink",
            "pg_advisory_lock", "pg_advisory_xact_lock", "pg_try_advisory_lock",
            "lo_import", "lo_export", "lo_unlink",
            "dblink", "dblink_exec", "dblink_connect",
            "pg_terminate_backend", "pg_cancel_backend", "pg_reload_conf",
            "pg_rotate_logfile", "pg_promote", "pg_switch_wal", "pg_create_restore_point",
            "pg_logical_emit_message", "pg_notify", "pg_export_snapshot",
            "set_config", "current_setting", "setval", "nextval", "ts_stat",
            "query_to_xml", "cursor_to_xml", "table_to_xml", "schema_to_xml", "database_to_xml",
            "generate_series", "md5"
    })
    void deniesAllPostgresHighRiskFunctionsAndVariants(String fn) {
        assertFunctionDenied("SELECT " + fn + "(1) FROM public.orders", DatabaseKind.POSTGRESQL, fn);
        assertFunctionDenied("SELECT " + fn.toUpperCase() + "(1) FROM public.orders", DatabaseKind.POSTGRESQL, fn);
        assertFunctionDenied("SELECT pg_catalog." + fn + "(1) FROM public.orders", DatabaseKind.POSTGRESQL, fn);
        assertFunctionDenied("SELECT \"" + fn + "\"(1) FROM public.orders", DatabaseKind.POSTGRESQL, fn);
        assertFunctionDenied("SELECT pg_catalog.\"" + fn + "\"(1) FROM public.orders", DatabaseKind.POSTGRESQL, fn);
        assertFunctionDenied("SELECT * FROM " + fn + "(1)", DatabaseKind.POSTGRESQL, fn);
        assertFunctionDenied("SELECT (SELECT " + fn + "(1)) FROM public.orders", DatabaseKind.POSTGRESQL, fn);
        assertFunctionDenied("SELECT * FROM public.orders, LATERAL (SELECT " + fn + "(1)) t", DatabaseKind.POSTGRESQL, fn);
        assertFunctionDenied("SELECT * FROM public.orders, LATERAL " + fn + "(1)", DatabaseKind.POSTGRESQL, fn);
        assertFunctionDenied("SELECT " + fn + "(1) OVER () FROM public.orders", DatabaseKind.POSTGRESQL, fn);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "load_file", "sleep", "benchmark",
            "get_lock", "release_lock", "release_all_locks", "is_used_lock", "is_free_lock",
            "master_pos_wait", "source_pos_wait",
            "wait_for_executed_gtid_set", "wait_until_sql_thread_after_gtids",
            "sys_exec", "sys_eval", "md5"
    })
    void deniesAllMysqlHighRiskFunctionsAndVariants(String fn) {
        assertFunctionDenied("SELECT " + fn + "(1) FROM orders", DatabaseKind.MYSQL, fn);
        assertFunctionDenied("SELECT " + fn.toUpperCase() + "(1) FROM orders", DatabaseKind.MYSQL, fn);
        assertFunctionDenied("SELECT `" + fn + "`(1) FROM orders", DatabaseKind.MYSQL, fn);
        assertFunctionDenied("SELECT `mysql`.`" + fn + "`(1) FROM orders", DatabaseKind.MYSQL, fn);
        assertFunctionDenied("SELECT (SELECT " + fn + "(1)) FROM orders", DatabaseKind.MYSQL, fn);
        assertFunctionDenied("SELECT " + fn + "(1) OVER () FROM orders", DatabaseKind.MYSQL, fn);
    }

    @Test
    void enforcesQualificationRulesPerDialect() {
        // PG allows unqualified and pg_catalog (unquoted any case or exact lowercase quoted)
        assertThat(guard.validate("SELECT pg_catalog.lower(name) FROM public.orders", DatabaseKind.POSTGRESQL)).isNotNull();
        assertThat(guard.validate("SELECT PG_CATALOG.lower(name) FROM public.orders", DatabaseKind.POSTGRESQL)).isNotNull();
        assertThat(guard.validate("SELECT \"pg_catalog\".lower(name) FROM public.orders", DatabaseKind.POSTGRESQL)).isNotNull();

        // PG rejects non-pg_catalog schema, case-sensitive quoted "PG_CATALOG", and 3-part names
        assertFunctionDenied("SELECT public.lower(name) FROM public.orders", DatabaseKind.POSTGRESQL, "lower");
        assertFunctionDenied("SELECT \"PG_CATALOG\".lower(name) FROM public.orders", DatabaseKind.POSTGRESQL, "lower");
        assertFunctionDenied("SELECT mydb.pg_catalog.lower(name) FROM public.orders", DatabaseKind.POSTGRESQL, "lower");
        assertFunctionDenied("SELECT public.count(*) OVER () FROM public.orders", DatabaseKind.POSTGRESQL, "count");

        // MySQL rejects ANY schema/db qualification even for whitelisted functions
        assertFunctionDenied("SELECT db.lower(name) FROM orders", DatabaseKind.MYSQL, "lower");
        assertFunctionDenied("SELECT pg_catalog.lower(name) FROM orders", DatabaseKind.MYSQL, "lower");
        assertFunctionDenied("SELECT `sales`.`lower`(name) FROM orders", DatabaseKind.MYSQL, "lower");
    }

    @Test
    void catchesDisallowedFunctionsInDeepNestedPositions() {
        List<String> pgDeepBypass = List.of(
                "SELECT id FROM public.orders WHERE pg_sleep(1) = 0",
                "SELECT id FROM public.orders GROUP BY id HAVING count(*) > pg_sleep(1)",
                "SELECT id FROM public.orders ORDER BY pg_sleep(1)",
                "SELECT id FROM public.orders LIMIT pg_sleep(1)",
                "SELECT id FROM public.orders OFFSET pg_sleep(1)",
                "SELECT DISTINCT ON (pg_sleep(1)) id FROM public.orders",
                "SELECT CASE WHEN pg_sleep(1) = 0 THEN 1 ELSE 0 END FROM public.orders",
                "SELECT count(*) FILTER (WHERE pg_sleep(1) = 0) FROM public.orders",
                "SELECT sum(amount) OVER (PARTITION BY pg_sleep(1)) FROM public.orders",
                "SELECT sum(amount) OVER (ORDER BY pg_sleep(1)) FROM public.orders",
                "SELECT sum(amount) OVER w FROM public.orders WINDOW w AS (PARTITION BY pg_sleep(1))",
                "SELECT string_agg(name, ',' ORDER BY pg_sleep(1)) FROM public.orders",
                "SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY pg_sleep(1)) FROM public.orders",
                "SELECT trim(BOTH pg_sleep(1) FROM name) FROM public.orders",
                "SELECT position(pg_sleep(1) IN name) FROM public.orders",
                "SELECT substring(name FROM pg_sleep(1) FOR 3) FROM public.orders",
                "SELECT CAST(pg_sleep(1) AS TEXT) FROM public.orders",
                "SELECT pg_sleep(1)::text FROM public.orders",
                "SELECT EXTRACT(YEAR FROM pg_sleep(1)) FROM public.orders",
                "SELECT pg_sleep(1) AT TIME ZONE 'UTC' FROM public.orders",
                "SELECT o.id FROM public.orders o JOIN public.customers c ON pg_sleep(1) = 0",
                "WITH cte AS (SELECT pg_sleep(1) AS x) SELECT x FROM cte"
        );
        for (String sql : pgDeepBypass) {
            assertFunctionDenied(sql, DatabaseKind.POSTGRESQL, "pg_sleep");
        }
    }

    private static final Set<String> WINDOW_FUNCTIONS = Set.of(
            "row_number", "rank", "dense_rank", "percent_rank", "cume_dist",
            "ntile", "lag", "lead", "first_value", "last_value", "nth_value");

    private static String sampleCallFor(String fn, DatabaseKind kind) {
        String table = kind == DatabaseKind.POSTGRESQL ? "public.orders" : "orders";
        if (fn.equals("current_date") || fn.equals("current_timestamp")) {
            return "SELECT " + fn + " FROM " + table;
        }
        if (fn.equals("now") || fn.equals("curdate")) {
            return "SELECT " + fn + "() FROM " + table;
        }
        if (fn.equals("percentile_cont") || fn.equals("percentile_disc")) {
            return "SELECT " + fn + "(0.5) WITHIN GROUP (ORDER BY amount) FROM " + table;
        }
        if (WINDOW_FUNCTIONS.contains(fn)) {
            return switch (fn) {
                case "row_number", "rank", "dense_rank", "percent_rank", "cume_dist" ->
                        "SELECT " + fn + "() OVER (ORDER BY id) FROM " + table;
                case "ntile" -> "SELECT ntile(4) OVER (ORDER BY id) FROM " + table;
                case "nth_value" -> "SELECT nth_value(amount, 2) OVER (ORDER BY id) FROM " + table;
                default -> "SELECT " + fn + "(amount) OVER (ORDER BY id) FROM " + table;
            };
        }
        if (fn.equals("date_add") || fn.equals("date_sub")) {
            return "SELECT " + fn + "(created_at, INTERVAL 1 DAY) FROM " + table;
        }
        if (fn.equals("timestampdiff") || fn.equals("timestampadd")) {
            return fn.equals("timestampdiff")
                    ? "SELECT timestampdiff(DAY, a, b) FROM " + table
                    : "SELECT timestampadd(DAY, 1, a) FROM " + table;
        }
        if (fn.equals("position")) {
            return "SELECT position('a' IN name) FROM " + table;
        }
        if (fn.equals("substring")) {
            return "SELECT substring(name FROM 1 FOR 3) FROM " + table;
        }
        if (fn.equals("group_concat")) {
            return "SELECT group_concat(name ORDER BY id SEPARATOR ',') FROM " + table;
        }
        if (fn.equals("string_agg")) {
            return "SELECT string_agg(name, ',' ORDER BY id) FROM " + table;
        }
        if (fn.equals("if")) {
            return "SELECT if(amount > 0, 1, 0) FROM " + table;
        }
        return "SELECT " + fn + "(x) FROM " + table;
    }

    private void assertFunctionDenied(String sql, DatabaseKind kind, String expectedFunction) {
        ApiException ex = catchThrowableOfType(ApiException.class, () -> guard.validate(sql, kind));
        assertThat(ex).as("Expected FUNCTION_NOT_ALLOWED(%s) for [%s] (%s)", expectedFunction, sql, kind).isNotNull();
        assertThat(ex.code()).isEqualTo(ErrorCode.SQL_NOT_ALLOWED);
        assertThat(ex.details()).isInstanceOf(SqlNotAllowedDetails.class);
        SqlNotAllowedDetails details = (SqlNotAllowedDetails) ex.details();
        assertThat(details.reason()).isEqualTo(SqlNotAllowedReason.FUNCTION_NOT_ALLOWED);
        assertThat(details.function()).isEqualTo(expectedFunction);
    }
}
