package org.aibi.datasource.privilege;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * One row of MySQL's {@code SHOW GRANTS}, parsed (ADR-006 §1, MySQL rule 1). The output has three shapes, as
 * produced by MySQL 8.4 (checked on mysql:8.4.13):
 * <pre>
 * GRANT SELECT, INSERT (`a`, `b`) ON `db`.`t` TO `u`@`%` [WITH GRANT OPTION]     privileges
 * GRANT EXECUTE ON PROCEDURE `db`.`p` TO `u`@`%`                                  routine privileges
 * GRANT PROXY ON `other`@`%` TO `u`@`%` [WITH GRANT OPTION]                       proxy
 * GRANT `role`@`%`,`role2`@`%` TO `u`@`%` [WITH ADMIN OPTION]                     roles
 * REVOKE INSERT ON `mysql`.* FROM `u`@`%`                                         partial revoke
 * </pre>
 * Identifiers are always back-quoted with {@code ``} as the escape, so names may hold spaces, commas or the word
 * {@code ON}; the parser reads them character by character instead of splitting the text. Anything else is
 * rejected with {@link IllegalArgumentException}, which the inspector reports as {@code UNKNOWN} (fail-closed).
 */
sealed interface MysqlGrant {

    /** A privilege as listed; {@code name} upper case with single spaces, {@code columns} if it has a column list. */
    record Privilege(String name, boolean columns) {
    }

    enum ScopeKind {
        /** {@code *.*}. */
        GLOBAL,
        /** {@code db.*}. */
        DATABASE,
        /** {@code db.table}. */
        TABLE,
        /** {@code PROCEDURE db.p}. */
        PROCEDURE,
        /** {@code FUNCTION db.f}. */
        FUNCTION,
        /** {@code user@host} of a {@code PROXY} grant. */
        ACCOUNT
    }

    /** {@code database} and {@code object} are unquoted; {@code null} where the scope has a {@code *}. */
    record Scope(ScopeKind kind, String database, String object) {
    }

    record Privileges(List<Privilege> privileges, Scope scope, boolean grantOption) implements MysqlGrant {
    }

    /** {@code GRANT role TO account}: the account may activate these roles. */
    record Roles(List<Account> roles) implements MysqlGrant {
    }

    /** A partial revoke: it only ever removes privileges, so the check ignores it (over-reports at worst). */
    record Revoke() implements MysqlGrant {
    }

    /** An account or role name, unquoted. */
    record Account(String user, String host) {

        /** Back-quoted form for {@code SHOW GRANTS ... USING}. */
        String quoted() {
            return quote(user) + "@" + quote(host);
        }

        @Override
        public String toString() {
            return user + "@" + host;
        }

        private static String quote(String identifier) {
            return "`" + identifier.replace("`", "``") + "`";
        }
    }

    static MysqlGrant parse(String line) {
        Objects.requireNonNull(line, "line");
        Cursor cursor = new Cursor(line);
        if (cursor.keyword("REVOKE")) {
            return new Revoke();
        }
        cursor.expectKeyword("GRANT");
        if (cursor.peek() == '`') {
            List<Account> roles = new ArrayList<>();
            do {
                roles.add(cursor.account());
            } while (cursor.symbol(','));
            cursor.expectKeyword("TO");
            cursor.account();
            if (cursor.keyword("WITH")) {
                cursor.expectKeyword("ADMIN");
                cursor.expectKeyword("OPTION");
            }
            cursor.expectEnd();
            return new Roles(List.copyOf(roles));
        }
        List<Privilege> privileges = new ArrayList<>();
        do {
            privileges.add(cursor.privilege());
        } while (cursor.symbol(','));
        cursor.expectKeyword("ON");
        Scope scope = cursor.scope();
        cursor.expectKeyword("TO");
        cursor.account();
        boolean grantOption = false;
        if (cursor.keyword("WITH")) {
            cursor.expectKeyword("GRANT");
            cursor.expectKeyword("OPTION");
            grantOption = true;
        }
        cursor.expectEnd();
        return new Privileges(List.copyOf(privileges), scope, grantOption);
    }

    /** Reads {@link #parse}'s input; every method skips the blanks before what it reads. */
    class Cursor {

        private final String text;
        private int pos;

        Cursor(String text) {
            this.text = text;
        }

        char peek() {
            skipBlanks();
            return pos < text.length() ? text.charAt(pos) : '\0';
        }

        boolean symbol(char c) {
            if (peek() == c) {
                pos++;
                return true;
            }
            return false;
        }

        /** Consumes {@code word} (any case) if it comes next as a whole word. */
        boolean keyword(String word) {
            skipBlanks();
            int end = pos + word.length();
            if (end <= text.length() && text.regionMatches(true, pos, word, 0, word.length())
                    && (end == text.length() || !isWordChar(text.charAt(end)))) {
                pos = end;
                return true;
            }
            return false;
        }

        void expectKeyword(String word) {
            if (!keyword(word)) {
                throw fail("expected " + word);
            }
        }

        void expectEnd() {
            skipBlanks();
            if (pos != text.length()) {
                throw fail("unexpected text");
            }
        }

        /** Words of a privilege name up to {@code ,}, {@code (} or {@code ON}, then an optional column list. */
        Privilege privilege() {
            List<String> words = new ArrayList<>();
            while (true) {
                skipBlanks();
                int start = pos;
                while (pos < text.length() && isWordChar(text.charAt(pos))) {
                    pos++;
                }
                String word = text.substring(start, pos);
                if (word.isEmpty()) {
                    break;
                }
                if (word.equalsIgnoreCase("ON")) {
                    pos = start;
                    break;
                }
                words.add(word.toUpperCase(Locale.ROOT));
            }
            if (words.isEmpty()) {
                throw fail("expected a privilege");
            }
            boolean columns = false;
            if (symbol('(')) {
                do {
                    identifier();
                } while (symbol(','));
                if (!symbol(')')) {
                    throw fail("expected )");
                }
                columns = true;
            }
            return new Privilege(String.join(" ", words), columns);
        }

        Scope scope() {
            ScopeKind routine = keyword("PROCEDURE") ? ScopeKind.PROCEDURE
                    : keyword("FUNCTION") ? ScopeKind.FUNCTION : null;
            if (routine == null && keyword("TABLE")) {
                routine = ScopeKind.TABLE;
            }
            String first = nameOrStar();
            if (routine == null && first != null && symbol('@')) {
                return new Scope(ScopeKind.ACCOUNT, first, identifier());
            }
            if (!symbol('.')) {
                throw fail("expected .");
            }
            String second = nameOrStar();
            if (first == null) {
                if (second != null || routine != null) {
                    throw fail("unexpected *.name");
                }
                return new Scope(ScopeKind.GLOBAL, null, null);
            }
            if (second == null) {
                if (routine != null) {
                    throw fail("unexpected routine db.*");
                }
                return new Scope(ScopeKind.DATABASE, first, null);
            }
            return new Scope(routine == null ? ScopeKind.TABLE : routine, first, second);
        }

        Account account() {
            String user = identifier();
            if (!symbol('@')) {
                throw fail("expected @");
            }
            return new Account(user, identifier());
        }

        /** {@code *} → {@code null}; otherwise a back-quoted identifier. */
        private String nameOrStar() {
            if (symbol('*')) {
                return null;
            }
            return identifier();
        }

        /** A back-quoted identifier, unquoted ({@code ``} is one back quote). */
        String identifier() {
            return quoted('`');
        }

        String quoted(char quote) {
            if (!symbol(quote)) {
                throw fail("expected quoted value");
            }
            StringBuilder name = new StringBuilder();
            while (pos < text.length()) {
                char c = text.charAt(pos++);
                if (c == quote) {
                    if (pos < text.length() && text.charAt(pos) == quote) {
                        name.append(quote);
                        pos++;
                    } else {
                        return name.toString();
                    }
                } else {
                    name.append(c);
                }
            }
            throw fail("unterminated value");
        }

        String word() {
            skipBlanks();
            int start = pos;
            while (pos < text.length() && isWordChar(text.charAt(pos))) {
                pos++;
            }
            if (start == pos) {
                throw fail("expected word");
            }
            return text.substring(start, pos);
        }

        private void skipBlanks() {
            while (pos < text.length() && text.charAt(pos) == ' ') {
                pos++;
            }
        }

        private static boolean isWordChar(char c) {
            return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_';
        }

        private IllegalArgumentException fail(String what) {
            return new IllegalArgumentException(what + " at " + pos);
        }
    }
}
