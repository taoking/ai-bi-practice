package org.aibi.query.sqlguard;

import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.parser.CCJSqlParser;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.parser.ParseException;
import net.sf.jsqlparser.parser.Token;
import net.sf.jsqlparser.parser.TokenMgrException;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.datasource.api.DatabaseKind;
import org.springframework.stereotype.Component;

/**
 * Three-layer SQL safety validator for SQL datasets (ADR-006 §4, DS-16 / US-19).
 *
 * <p>Pipeline:
 * <ol>
 *   <li>Preprocessing: enforce {@value #MAX_SQL_LENGTH} char limit, trim ASCII whitespace and at
 *       most one trailing semicolon.</li>
 *   <li>Layer 1 ({@link SqlLexer}): lexical whitelist scan before parsing.</li>
 *   <li>Layer 2 (JSqlParser 5.4): parse with locked feature flags; syntax errors map to 422
 *       {@code SQL_PARSE_ERROR} with 1-based line/column when available.</li>
 *   <li>Layer 3 ({@link NodeWhitelist} + {@link FunctionWhitelist}): single read-only SELECT,
 *       forbidden clauses, expression node whitelist, PG schema prefix requirement, system schema
 *       ban, and dialect-aware function whitelist.</li>
 * </ol>
 *
 * <p>This is the sole producer of {@link ValidatedSql}.
 */
@Component
public class SqlGuard {

    /** Maximum accepted raw SQL length in UTF-16 chars (ADR-006 §4.1, openapi.yaml SqlText). */
    public static final int MAX_SQL_LENGTH = 20_000;

    /** JSqlParser 5.4 feature flags locked as explicit constants (ADR-006 §4.4). */
    static final boolean ALLOW_SQUARE_BRACKET_QUOTATION = false;
    static final boolean ALLOW_UNSUPPORTED_STATEMENTS = false;
    static final boolean ALLOW_BACKSLASH_ESCAPE_CHARACTER = false;
    static final boolean ALLOW_DOUBLE_QUOTED_STRINGS = false;
    static final boolean ALLOW_DOLLAR_QUOTED_STRING_TAGS = false;
    static final boolean ALLOW_HASH_LINE_COMMENTS = false;
    static final long PARSER_TIMEOUT_MS = 8_000L;
    static final int ALLOWED_NESTING_DEPTH = 10;

    private static final Pattern LINE_COL_PATTERN =
            Pattern.compile("line\\s+(\\d+),\\s*column\\s+(\\d+)", Pattern.CASE_INSENSITIVE);

    /**
     * Validates {@code rawSql} against all three whitelist layers for {@code kind} and returns a
     * {@link ValidatedSql} on success, or throws 422 {@code SQL_NOT_ALLOWED} / {@code SQL_PARSE_ERROR}.
     */
    public ValidatedSql validate(String rawSql, DatabaseKind kind) {
        Objects.requireNonNull(rawSql, "rawSql");
        Objects.requireNonNull(kind, "kind");

        // 1. Preprocessing: length check, strip trailing ASCII whitespace and one trailing semicolon
        if (rawSql.length() > MAX_SQL_LENGTH) {
            throw new ApiException(
                    ErrorCode.SQL_NOT_ALLOWED,
                    "SQL 长度不能超过 " + MAX_SQL_LENGTH + " 字符",
                    SqlNotAllowedDetails.of(SqlNotAllowedReason.TOO_LONG));
        }

        int end = trimTrailingAsciiWhitespace(rawSql, rawSql.length());
        if (end > 0 && rawSql.charAt(end - 1) == ';') {
            end = trimTrailingAsciiWhitespace(rawSql, end - 1);
        }
        int start = skipLeadingAsciiWhitespace(rawSql, end);
        if (start >= end) {
            throw new ApiException(ErrorCode.SQL_PARSE_ERROR, "SQL 不能为空", null);
        }

        // Preserve leading ASCII whitespace during lexing/parsing so reported line/column match rawSql
        String forScanAndParse = rawSql.substring(0, end);
        String trimmedSql = rawSql.substring(start, end);

        // 2. Layer 1: lexical whitelist
        List<SqlLexer.Token> tokens = SqlLexer.scan(forScanAndParse, kind);

        // Catch MySQL legacy locking clause (JSqlParser 5.4 does not recognize LOCK IN SHARE MODE)
        if (containsLockInShareMode(tokens)) {
            throw new ApiException(
                    ErrorCode.SQL_NOT_ALLOWED,
                    "不允许使用写入或加锁子句",
                    SqlNotAllowedDetails.of(SqlNotAllowedReason.FORBIDDEN_CLAUSE));
        }

        // 3. Layer 2: JSqlParser 5.4 parsing
        Statements statements = parseStatements(forScanAndParse);
        if (statements == null || statements.isEmpty()) {
            throw new ApiException(ErrorCode.SQL_PARSE_ERROR, ErrorCode.SQL_PARSE_ERROR.defaultMessage(), null);
        }
        if (statements.size() != 1) {
            throw new ApiException(
                    ErrorCode.SQL_NOT_ALLOWED,
                    "只允许单条 SQL 语句",
                    SqlNotAllowedDetails.of(SqlNotAllowedReason.MULTIPLE_STATEMENTS));
        }

        Statement statement = statements.get(0);
        if (statement == null) {
            throw new ApiException(ErrorCode.SQL_PARSE_ERROR, ErrorCode.SQL_PARSE_ERROR.defaultMessage(), null);
        }

        // 4. Layer 3: AST node, clause, schema, and function whitelists
        NodeWhitelist.validateStatement(statement, kind);

        return new ValidatedSql(trimmedSql, kind);
    }

    static void configureParser(CCJSqlParser parser) {
        parser.withSquareBracketQuotation(ALLOW_SQUARE_BRACKET_QUOTATION);
        parser.withUnsupportedStatements(ALLOW_UNSUPPORTED_STATEMENTS);
        parser.withBackslashEscapeCharacter(ALLOW_BACKSLASH_ESCAPE_CHARACTER);
        parser.withDoubleQuotedStrings(ALLOW_DOUBLE_QUOTED_STRINGS);
        parser.withDollarQuotedStringTags(ALLOW_DOLLAR_QUOTED_STRING_TAGS);
        parser.withHashLineComments(ALLOW_HASH_LINE_COMMENTS);
        parser.withTimeOut(PARSER_TIMEOUT_MS);
        parser.withAllowedNestingDepth(ALLOWED_NESTING_DEPTH);
    }

    private static Statements parseStatements(String sql) {
        try {
            return CCJSqlParserUtil.parseStatements(sql, SqlGuard::configureParser);
        } catch (JSQLParserException ex) {
            SqlParseErrorDetails details = extractLocation(ex);
            String message = details != null && details.line() != null && details.column() != null
                    ? "SQL 解析失败（第 " + details.line() + " 行第 " + details.column() + " 列）"
                    : ErrorCode.SQL_PARSE_ERROR.defaultMessage();
            // CR-004: omit JSQLParserException cause so DEBUG logs never leak SQL tokens/literals from ParseException.
            throw new ApiException(ErrorCode.SQL_PARSE_ERROR, message, details);
        }
    }

    private static SqlParseErrorDetails extractLocation(Throwable throwable) {
        for (Throwable cur = throwable; cur != null; cur = cur.getCause()) {
            if (cur instanceof ParseException pe) {
                if (pe.currentToken != null) {
                    Token tok = pe.currentToken.next != null ? pe.currentToken.next : pe.currentToken;
                    if (tok.beginLine >= 1 && tok.beginColumn >= 1) {
                        return new SqlParseErrorDetails(tok.beginLine, tok.beginColumn);
                    }
                }
                SqlParseErrorDetails fromMsg = parseLocationFromMessage(pe.getMessage());
                if (fromMsg != null) {
                    return fromMsg;
                }
            } else if (cur instanceof TokenMgrException tme) {
                SqlParseErrorDetails fromMsg = parseLocationFromMessage(tme.getMessage());
                if (fromMsg != null) {
                    return fromMsg;
                }
            }
        }
        return null;
    }

    private static SqlParseErrorDetails parseLocationFromMessage(String message) {
        if (message == null) {
            return null;
        }
        Matcher matcher = LINE_COL_PATTERN.matcher(message);
        if (!matcher.find()) {
            return null;
        }
        try {
            int line = Integer.parseInt(matcher.group(1));
            int column = Integer.parseInt(matcher.group(2));
            if (line >= 1 && column >= 1) {
                return new SqlParseErrorDetails(line, column);
            }
        } catch (NumberFormatException ignored) {
            return null;
        }
        return null;
    }

    private static boolean containsLockInShareMode(List<SqlLexer.Token> tokens) {
        for (int i = 0; i + 3 < tokens.size(); i++) {
            if (isUnquotedKeyword(tokens.get(i), "LOCK")
                    && isUnquotedKeyword(tokens.get(i + 1), "IN")
                    && isUnquotedKeyword(tokens.get(i + 2), "SHARE")
                    && isUnquotedKeyword(tokens.get(i + 3), "MODE")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isUnquotedKeyword(SqlLexer.Token token, String keyword) {
        return token.kind() == SqlLexer.TokenKind.IDENTIFIER && token.text().equalsIgnoreCase(keyword);
    }

    private static int trimTrailingAsciiWhitespace(String s, int endExclusive) {
        int i = endExclusive;
        while (i > 0 && SqlLexer.isAsciiWhitespace(s.charAt(i - 1))) {
            i--;
        }
        return i;
    }

    private static int skipLeadingAsciiWhitespace(String s, int endExclusive) {
        int i = 0;
        while (i < endExclusive && SqlLexer.isAsciiWhitespace(s.charAt(i))) {
            i++;
        }
        return i;
    }
}
