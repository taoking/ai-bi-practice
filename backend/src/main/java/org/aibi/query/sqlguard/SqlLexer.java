package org.aibi.query.sqlguard;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.datasource.api.DatabaseKind;

/**
 * Layer 1 lexical whitelist scanner (ADR-006 §4.2).
 *
 * <p>Scans raw SQL before JSqlParser sees it, accepting only explicitly listed ASCII whitespace,
 * ASCII identifiers, unescaped dialect-specific quoted identifiers, unprefixed backslash-free
 * single-quoted strings, plain decimal/scientific numbers, and listed operators/punctuation. Any
 * other character or token form is rejected immediately with 422 {@code SQL_NOT_ALLOWED}
 * ({@link SqlNotAllowedReason#UNSUPPORTED_SYNTAX}) and exact 1-based line/column, while unquoted
 * semicolons are rejected as {@link SqlNotAllowedReason#MULTIPLE_STATEMENTS}.
 */
final class SqlLexer {

    enum TokenKind {
        IDENTIFIER,
        QUOTED_IDENTIFIER,
        STRING,
        NUMBER,
        OPERATOR
    }

    record Token(TokenKind kind, String text, int line, int column) {
    }

    private SqlLexer() {
    }

    static List<Token> scan(String sql, DatabaseKind kind) {
        Objects.requireNonNull(sql, "sql");
        Objects.requireNonNull(kind, "kind");

        List<Token> tokens = new ArrayList<>();
        int len = sql.length();
        int i = 0;
        int line = 1;
        int col = 1;
        TokenKind lastAdjacentKind = null;

        while (i < len) {
            char ch = sql.charAt(i);

            // 1. ASCII whitespace only: space, \t, \r, \n
            if (isAsciiWhitespace(ch)) {
                lastAdjacentKind = null;
                if (ch == '\r') {
                    if (i + 1 < len && sql.charAt(i + 1) == '\n') {
                        i += 2;
                    } else {
                        i++;
                    }
                    line++;
                    col = 1;
                } else if (ch == '\n') {
                    i++;
                    line++;
                    col = 1;
                } else {
                    i++;
                    col++;
                }
                continue;
            }

            // Global single-char bans outside literals too (? everywhere; $ everywhere in PG)
            if (ch == '?' || (kind == DatabaseKind.POSTGRESQL && ch == '$')) {
                throw unsupportedSyntax(line, col);
            }

            // Remaining semicolon after preprocessing's single trailing ';' removal => multiple statements
            if (ch == ';') {
                throw new ApiException(
                        ErrorCode.SQL_NOT_ALLOWED,
                        "只允许单条 SQL 语句",
                        SqlNotAllowedDetails.at(SqlNotAllowedReason.MULTIPLE_STATEMENTS, line, col));
            }

            // 2. Unquoted ASCII identifier / keyword: [A-Za-z_][A-Za-z0-9_]*
            if (isAsciiIdentStart(ch)) {
                int start = i;
                int startLine = line;
                int startCol = col;
                i++;
                col++;
                while (i < len && isAsciiIdentPart(sql.charAt(i))) {
                    i++;
                    col++;
                }
                tokens.add(new Token(TokenKind.IDENTIFIER, sql.substring(start, i), startLine, startCol));
                lastAdjacentKind = TokenKind.IDENTIFIER;
                continue;
            }

            // 3. Quoted identifier: "..." for PG, `...` for MySQL, no escaping
            if (ch == '"' || ch == '`') {
                boolean allowedQuote = (kind == DatabaseKind.POSTGRESQL && ch == '"')
                        || (kind == DatabaseKind.MYSQL && ch == '`');
                if (!allowedQuote) {
                    throw unsupportedSyntax(line, col);
                }
                int start = i;
                int startLine = line;
                int startCol = col;
                char quote = ch;
                i++;
                col++;
                boolean closed = false;
                while (i < len) {
                    char c = sql.charAt(i);
                    if (c == quote) {
                        // Reject empty quoted identifier ("" / ``) and doubled-quote escapes ("a""b" / `a``b`)
                        if (i == start + 1 || (i + 1 < len && sql.charAt(i + 1) == quote)) {
                            throw unsupportedSyntax(line, col);
                        }
                        i++;
                        col++;
                        closed = true;
                        break;
                    }
                    if (c == '\\' || c == '?' || (kind == DatabaseKind.POSTGRESQL && c == '$')
                            || Character.isISOControl(c)) {
                        throw unsupportedSyntax(line, col);
                    }
                    i++;
                    col++;
                }
                if (!closed) {
                    throw unsupportedSyntax(startLine, startCol);
                }
                tokens.add(new Token(TokenKind.QUOTED_IDENTIFIER, sql.substring(start, i), startLine, startCol));
                lastAdjacentKind = TokenKind.QUOTED_IDENTIFIER;
                continue;
            }

            // 4. Single-quoted string literal: '...', '' escapes single quote, no prefix, no backslash
            if (ch == '\'') {
                if (lastAdjacentKind == TokenKind.IDENTIFIER
                        || lastAdjacentKind == TokenKind.NUMBER
                        || lastAdjacentKind == TokenKind.QUOTED_IDENTIFIER
                        || lastAdjacentKind == TokenKind.STRING) {
                    throw unsupportedSyntax(line, col);
                }
                int start = i;
                int startLine = line;
                int startCol = col;
                i++;
                col++;
                boolean closed = false;
                while (i < len) {
                    char c = sql.charAt(i);
                    if (c == '\'') {
                        if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                            i += 2;
                            col += 2;
                            continue;
                        }
                        i++;
                        col++;
                        closed = true;
                        break;
                    }
                    if (c == '\\' || c == '?' || (kind == DatabaseKind.POSTGRESQL && c == '$')) {
                        throw unsupportedSyntax(line, col);
                    }
                    if (c == '\r') {
                        if (i + 1 < len && sql.charAt(i + 1) == '\n') {
                            i += 2;
                        } else {
                            i++;
                        }
                        line++;
                        col = 1;
                        continue;
                    }
                    if (c == '\n') {
                        i++;
                        line++;
                        col = 1;
                        continue;
                    }
                    if (Character.isISOControl(c) && c != '\t') {
                        throw unsupportedSyntax(line, col);
                    }
                    i++;
                    col++;
                }
                if (!closed) {
                    throw unsupportedSyntax(startLine, startCol);
                }
                tokens.add(new Token(TokenKind.STRING, sql.substring(start, i), startLine, startCol));
                lastAdjacentKind = TokenKind.STRING;
                continue;
            }

            // 5. Number: [0-9]+(\.[0-9]*)?([eE][+-]?[0-9]+)? or \.[0-9]+([eE][+-]?[0-9]+)?
            if (isAsciiDigit(ch) || (ch == '.' && i + 1 < len && isAsciiDigit(sql.charAt(i + 1)))) {
                int start = i;
                int startLine = line;
                int startCol = col;
                if (ch == '.') {
                    i++;
                    col++;
                    while (i < len && isAsciiDigit(sql.charAt(i))) {
                        i++;
                        col++;
                    }
                } else {
                    while (i < len && isAsciiDigit(sql.charAt(i))) {
                        i++;
                        col++;
                    }
                    if (i < len && sql.charAt(i) == '.') {
                        i++;
                        col++;
                        while (i < len && isAsciiDigit(sql.charAt(i))) {
                            i++;
                            col++;
                        }
                    }
                }
                // Optional exponent only if followed by optional [+-] and at least one digit
                if (i < len && (sql.charAt(i) == 'e' || sql.charAt(i) == 'E')) {
                    int expPos = i + 1;
                    if (expPos < len && (sql.charAt(expPos) == '+' || sql.charAt(expPos) == '-')) {
                        expPos++;
                    }
                    if (expPos < len && isAsciiDigit(sql.charAt(expPos))) {
                        while (expPos < len && isAsciiDigit(sql.charAt(expPos))) {
                            expPos++;
                        }
                        col += (expPos - i);
                        i = expPos;
                    }
                }
                // Must not be immediately followed by ASCII letter, digit, or underscore (blocks 0x1F, 1_000, 1e)
                if (i < len && (isAsciiIdentPart(sql.charAt(i)))) {
                    throw unsupportedSyntax(line, col);
                }
                tokens.add(new Token(TokenKind.NUMBER, sql.substring(start, i), startLine, startCol));
                lastAdjacentKind = TokenKind.NUMBER;
                continue;
            }

            // 6. Operators and punctuation (longest match, plus explicit rejection of comment/forbidden starts)
            char next = (i + 1 < len) ? sql.charAt(i + 1) : '\0';
            char third = (i + 2 < len) ? sql.charAt(i + 2) : '\0';

            // Comment starts and disallowed multi-char operators made of otherwise-allowed chars
            if ((ch == '-' && (next == '-' || next == '>'))
                    || (ch == '/' && next == '*')
                    || (ch == '*' && next == '/')
                    || (ch == '<' && next == '=' && third == '>')
                    || (ch == '<' && next == '<')
                    || (ch == '>' && next == '>')
                    || (ch == '=' && next == '>')) {
                throw unsupportedSyntax(line, col);
            }

            // PG-only 2-char operators: || and ::
            if (kind == DatabaseKind.POSTGRESQL) {
                if (ch == '|' && next == '|') {
                    if (third == '|') {
                        throw unsupportedSyntax(line, col + 2);
                    }
                    tokens.add(new Token(TokenKind.OPERATOR, "||", line, col));
                    i += 2;
                    col += 2;
                    lastAdjacentKind = TokenKind.OPERATOR;
                    continue;
                }
                if (ch == ':' && next == ':') {
                    if (third == ':') {
                        throw unsupportedSyntax(line, col + 2);
                    }
                    tokens.add(new Token(TokenKind.OPERATOR, "::", line, col));
                    i += 2;
                    col += 2;
                    lastAdjacentKind = TokenKind.OPERATOR;
                    continue;
                }
            }

            // Common 2-char comparison operators
            if ((ch == '<' && (next == '=' || next == '>'))
                    || (ch == '>' && next == '=')
                    || (ch == '!' && next == '=')) {
                tokens.add(new Token(TokenKind.OPERATOR, sql.substring(i, i + 2), line, col));
                i += 2;
                col += 2;
                lastAdjacentKind = TokenKind.OPERATOR;
                continue;
            }

            // Common 1-char operators & punctuation
            if (isSingleCharOperator(ch)) {
                tokens.add(new Token(TokenKind.OPERATOR, String.valueOf(ch), line, col));
                i++;
                col++;
                lastAdjacentKind = TokenKind.OPERATOR;
                continue;
            }

            // Everything else is outside the lexical whitelist
            throw unsupportedSyntax(line, col);
        }

        return tokens;
    }

    static boolean isAsciiWhitespace(char ch) {
        return ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n';
    }

    private static boolean isAsciiIdentStart(char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || ch == '_';
    }

    private static boolean isAsciiIdentPart(char ch) {
        return isAsciiIdentStart(ch) || isAsciiDigit(ch);
    }

    private static boolean isAsciiDigit(char ch) {
        return ch >= '0' && ch <= '9';
    }

    private static boolean isSingleCharOperator(char ch) {
        return switch (ch) {
            case '(', ')', ',', '.', '+', '-', '*', '/', '%', '=', '<', '>' -> true;
            default -> false;
        };
    }

    private static ApiException unsupportedSyntax(int line, int column) {
        return new ApiException(
                ErrorCode.SQL_NOT_ALLOWED,
                "不支持的写法（第 " + line + " 行第 " + column + " 列）",
                SqlNotAllowedDetails.unsupportedSyntax(line, column));
    }
}
