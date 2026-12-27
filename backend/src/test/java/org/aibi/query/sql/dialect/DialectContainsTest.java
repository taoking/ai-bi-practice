package org.aibi.query.sql.dialect;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.aibi.common.error.ErrorCode;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.sql.ast.OrderItem;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The ESCAPE clause and the escaped pattern of "contains" belong together (ADR-003 rule 5, PR #116 review): for
 * every dialect, the escape character is read back from the rendered SQL and used to interpret the bound pattern
 * the way LIKE would. Every text must then match exactly the strings that contain it, wildcards included.
 */
class DialectContainsTest {

    static final Pattern ESCAPE_CLAUSE = Pattern.compile("^LOWER\\(x\\) LIKE LOWER\\(\\?\\) ESCAPE '(.)'$");
    static final List<String> TEXTS = List.of("mouse", "50%", "snake_case", "!", "!%", "a!_b", "100%_", "C:\\data",
            "\\%", "%%", "__", "`", "\"", "' OR 1=1 --", "#", "$1", "?", "");

    static Stream<Dialect> dialects() {
        return Arrays.stream(DatabaseKind.values()).map(Dialect::forKind);
    }

    @ParameterizedTest
    @MethodSource("dialects")
    void theRenderedEscapeIsTheOneThePatternUses(Dialect dialect) {
        Matcher clause = ESCAPE_CLAUSE.matcher(dialect.renderContainsIgnoreCase("x"));
        assertThat(clause.matches()).as(dialect.renderContainsIgnoreCase("x")).isTrue();
        char escape = clause.group(1).charAt(0);
        assertThat(escape).isEqualTo(dialect.likeEscape());

        for (String text : TEXTS) {
            Pattern like = likeToRegex(dialect.containsPattern(text), escape);
            assertThat(like.matcher("before " + text + " after").matches()).as("%s contains %s", dialect.kind(), text)
                    .isTrue();
            assertThat(like.matcher(text).matches()).isTrue();
        }
        // Wildcards and the escape character match only themselves.
        assertThat(likeToRegex(dialect.containsPattern("50%"), escape).matcher("500G 移动硬盘").matches()).isFalse();
        assertThat(likeToRegex(dialect.containsPattern("snake_case"), escape).matcher("snake-case 胶带").matches()).isFalse();
        assertThat(likeToRegex(dialect.containsPattern("a" + escape + "b"), escape).matcher("ab").matches()).isFalse();
    }

    /**
     * Quotes, backslash, wildcards, NUL; and characters with a case, because {@code LOWER} rewrites the pattern but
     * not the {@code ESCAPE} clause (PR #123 review): upper and lower case letters, accented letters, {@code ß},
     * the Kelvin sign (lowers to {@code k}) and dotted capital I.
     */
    @ParameterizedTest
    @ValueSource(chars = {'\'', '\\', '%', '_', '\0', 'A', 'a', 'Z', 'z', 'É', 'é', 'ß', 'Ω', 'ω', '\u212A', '\u0130'})
    void anUnusableEscapeCharacterIsRejected(char escape) {
        Dialect broken = new EscapeOnly(escape);

        assertThatThrownBy(() -> broken.renderContainsIgnoreCase("x")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> broken.containsPattern("x")).isInstanceOf(IllegalStateException.class);
    }

    /** Characters without a case pass, so the check above is about case and not about letters in general. */
    @ParameterizedTest
    @ValueSource(chars = {'!', '#', '~', '^', '|', '0', '中'})
    void anEscapeCharacterWithoutACaseIsAccepted(char escape) {
        Dialect dialect = new EscapeOnly(escape);

        assertThat(dialect.renderContainsIgnoreCase("x")).isEqualTo("LOWER(x) LIKE LOWER(?) ESCAPE '" + escape + "'");
        assertThat(dialect.containsPattern("A" + escape + "%")).isEqualTo("%A" + escape + escape + escape + "%%");
    }

    /** LIKE semantics as a regex: {@code %} any run, {@code _} one character, {@code escape} makes the next literal. */
    static Pattern likeToRegex(String like, char escape) {
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < like.length(); i++) {
            char c = like.charAt(i);
            if (c == escape) {
                assertThat(i + 1).as("dangling escape in %s", like).isLessThan(like.length());
                regex.append(Pattern.quote(String.valueOf(like.charAt(++i))));
            } else if (c == '%') {
                regex.append(".*");
            } else if (c == '_') {
                regex.append('.');
            } else {
                regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(regex.toString(), Pattern.DOTALL);
    }

    /** Only {@link #likeEscape()} matters here. */
    record EscapeOnly(char likeEscape) implements Dialect {
        @Override
        public DatabaseKind kind() {
            return DatabaseKind.POSTGRESQL;
        }

        @Override
        public String quoteIdentifier(String identifier) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String renderLimit(int rows) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String renderTimeBucket(String expression, TimeGrain grain) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String renderAsText(String expression, DataType dataType) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String renderNullsLast(String expression, OrderItem.Direction direction) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String renderKeyRules(List<Key> keys) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String renderBoolean(boolean value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ErrorCode mapError(SQLException e) {
            throw new UnsupportedOperationException();
        }

        @Override
        public DialectCapabilities capabilities() {
            throw new UnsupportedOperationException();
        }
    }
}
