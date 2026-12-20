package org.aibi.query.sqlguard;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.datasource.api.DatabaseKind;

/**
 * Function whitelist and dialect-aware qualification rules (ADR-006 §4.7).
 *
 * <p>Functions are normalized by taking the last segment, stripping outer quotes (no escapes exist
 * after {@link SqlLexer}), and lowercasing. PostgreSQL allows unqualified calls or exact
 * {@code pg_catalog.} qualification; MySQL allows unqualified calls only. Adding a function
 * requires a PR with allow samples and review confirming no side effects or server file access.
 */
final class FunctionWhitelist {

    /** Functions allowed on both PostgreSQL and MySQL (ADR-006 §4.7). */
    static final Set<String> COMMON_FUNCTIONS = Set.of(
            // Aggregate (11)
            "count", "sum", "avg", "min", "max",
            "stddev", "stddev_pop", "stddev_samp", "variance", "var_pop", "var_samp",
            // Window (11)
            "row_number", "rank", "dense_rank", "percent_rank", "cume_dist",
            "ntile", "lag", "lead", "first_value", "last_value", "nth_value",
            // Conditional (4)
            "coalesce", "nullif", "greatest", "least",
            // String (20)
            "lower", "upper", "length", "char_length", "character_length",
            "substring", "substr", "trim", "ltrim", "rtrim",
            "replace", "concat", "concat_ws", "left", "right",
            "lpad", "rpad", "position", "reverse", "repeat",
            // Math (13)
            "abs", "ceil", "ceiling", "floor", "round", "mod",
            "power", "sqrt", "exp", "ln", "log", "log10", "sign",
            // Date / time (3)
            "now", "current_date", "current_timestamp"
    );

    /** Functions allowed only on PostgreSQL (ADR-006 §4.7). */
    static final Set<String> POSTGRES_ONLY_FUNCTIONS = Set.of(
            // Aggregate (5)
            "string_agg", "bool_and", "bool_or", "percentile_cont", "percentile_disc",
            // String (4)
            "initcap", "split_part", "strpos", "btrim",
            // Math (1)
            "trunc",
            // Date / time (8)
            "date_trunc", "date_part", "age", "make_date",
            "to_char", "to_date", "to_timestamp", "to_number"
    );

    /** Functions allowed only on MySQL (ADR-006 §4.7). */
    static final Set<String> MYSQL_ONLY_FUNCTIONS = Set.of(
            // Aggregate (2)
            "group_concat", "std",
            // Conditional (2)
            "if", "ifnull",
            // String (2)
            "locate", "instr",
            // Math (2)
            "truncate", "pow",
            // Date / time (29)
            "date", "year", "quarter", "month", "week", "weekday",
            "dayofweek", "dayofmonth", "dayofyear", "day", "hour", "minute", "second",
            "date_format", "str_to_date", "date_add", "date_sub", "adddate", "subdate",
            "datediff", "timestampdiff", "timestampadd", "last_day", "makedate",
            "curdate", "convert_tz", "from_unixtime", "unix_timestamp", "yearweek"
    );

    private static final Set<String> POSTGRES_ALLOWED;
    private static final Set<String> MYSQL_ALLOWED;

    static {
        Set<String> pg = new HashSet<>(COMMON_FUNCTIONS);
        pg.addAll(POSTGRES_ONLY_FUNCTIONS);
        POSTGRES_ALLOWED = Collections.unmodifiableSet(pg);

        Set<String> mysql = new HashSet<>(COMMON_FUNCTIONS);
        mysql.addAll(MYSQL_ONLY_FUNCTIONS);
        MYSQL_ALLOWED = Collections.unmodifiableSet(mysql);
    }

    private FunctionWhitelist() {
    }

    static Set<String> allowedFunctions(DatabaseKind kind) {
        return switch (Objects.requireNonNull(kind, "kind")) {
            case POSTGRESQL -> POSTGRES_ALLOWED;
            case MYSQL -> MYSQL_ALLOWED;
            case MARIADB -> throw new UnsupportedOperationException("MariaDB support pending");
        };
    }

    static boolean isAllowed(String normalizedName, DatabaseKind kind) {
        return allowedFunctions(kind).contains(normalizedName);
    }

    /**
     * Validates a function call represented by multipart identifier segments (as returned by
     * {@code Function.getMultipartName()} or {@link #splitQualifiedName(String)}) and returns the
     * normalized lowercase function name.
     */
    static String check(List<String> nameParts, DatabaseKind kind) {
        Objects.requireNonNull(kind, "kind");
        if (nameParts == null || nameParts.isEmpty()) {
            throw new ApiException(
                    ErrorCode.SQL_NOT_ALLOWED,
                    "不支持的 SQL 语法结构",
                    SqlNotAllowedDetails.of(SqlNotAllowedReason.FORBIDDEN_NODE));
        }

        String rawLast = nameParts.get(nameParts.size() - 1);
        String normalizedName = unquote(rawLast).toLowerCase(Locale.ROOT);

        if (nameParts.size() > 2) {
            throw functionNotAllowed(normalizedName);
        }

        if (nameParts.size() == 2) {
            String rawSchema = nameParts.get(0);
            if (kind == DatabaseKind.MYSQL) {
                throw functionNotAllowed(normalizedName);
            }
            // PostgreSQL: only pg_catalog (unquoted case-insensitive or exact double-quoted "pg_catalog")
            if (!isPostgresCatalogPrefix(rawSchema)) {
                throw functionNotAllowed(normalizedName);
            }
        }

        if (!isAllowed(normalizedName, kind)) {
            throw functionNotAllowed(normalizedName);
        }
        return normalizedName;
    }

    /**
     * Splits a single raw qualified name (such as {@code AnalyticExpression.getName()}) on dots
     * outside double quotes or backticks.
     */
    static List<String> splitQualifiedName(String rawName) {
        if (rawName == null || rawName.isEmpty()) {
            return List.of();
        }
        List<String> parts = new ArrayList<>();
        int start = 0;
        char inQuote = 0;
        for (int i = 0; i < rawName.length(); i++) {
            char ch = rawName.charAt(i);
            if (inQuote != 0) {
                if (ch == inQuote) {
                    inQuote = 0;
                }
            } else if (ch == '"' || ch == '`') {
                inQuote = ch;
            } else if (ch == '.') {
                parts.add(rawName.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(rawName.substring(start));
        return parts;
    }

    static String unquote(String identifier) {
        if (identifier == null || identifier.length() < 2) {
            return identifier == null ? "" : identifier;
        }
        char first = identifier.charAt(0);
        char last = identifier.charAt(identifier.length() - 1);
        if ((first == '"' && last == '"') || (first == '`' && last == '`')) {
            return identifier.substring(1, identifier.length() - 1);
        }
        return identifier;
    }

    private static boolean isPostgresCatalogPrefix(String rawSchema) {
        if (rawSchema == null || rawSchema.isEmpty()) {
            return false;
        }
        if (rawSchema.length() >= 2 && rawSchema.charAt(0) == '"' && rawSchema.charAt(rawSchema.length() - 1) == '"') {
            // Double-quoted identifier in PG is case-sensitive: "PG_CATALOG" is NOT pg_catalog
            return "pg_catalog".equals(unquote(rawSchema));
        }
        return "pg_catalog".equalsIgnoreCase(rawSchema);
    }

    static ApiException functionNotAllowed(String normalizedName) {
        return new ApiException(
                ErrorCode.SQL_NOT_ALLOWED,
                "不允许调用函数: " + normalizedName,
                SqlNotAllowedDetails.functionNotAllowed(normalizedName));
    }
}
