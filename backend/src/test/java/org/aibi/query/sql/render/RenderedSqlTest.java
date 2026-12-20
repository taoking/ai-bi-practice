package org.aibi.query.sql.render;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

class RenderedSqlTest {

    @Test
    void countsPlaceholdersOutsideQuotes() {
        assertThat(RenderedSql.placeholderCount("SELECT 1")).isZero();
        assertThat(RenderedSql.placeholderCount("SELECT \"a\" FROM \"t\" WHERE \"a\" = ? AND \"b\" IN (?, ?)")).isEqualTo(3);
        // Inside identifiers and literals a ? is not a placeholder, and doubled quotes do not end them.
        assertThat(RenderedSql.placeholderCount("SELECT \"a?b\", \"x\"\"?\" FROM t WHERE c = ?")).isEqualTo(1);
        assertThat(RenderedSql.placeholderCount("SELECT `a?`, `b``?` FROM t WHERE c LIKE ? ESCAPE '!'")).isEqualTo(1);
        assertThat(RenderedSql.placeholderCount("SELECT 'it''s?' WHERE a = ?")).isEqualTo(1);
    }

    @Test
    void anUnterminatedQuoteIsABug() {
        assertThatThrownBy(() -> RenderedSql.placeholderCount("SELECT \"a FROM t WHERE c = ?"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void paramsAreCopiedAndNeverNull() {
        List<Object> params = new java.util.ArrayList<>(List.of("x"));
        RenderedSql sql = new RenderedSql("SELECT ?", params);
        params.add("y");
        assertThat(sql.params()).containsExactly("x");
        assertThatThrownBy(() -> new RenderedSql("SELECT ?", Arrays.asList((Object) null)))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void toStringLeavesSqlTextAndValuesOut() {
        String sql = "SELECT 'SECRET_LITERAL_42' WHERE a = ?";
        assertThat(new RenderedSql(sql, List.of("secret-1")).toString())
                .isEqualTo("RenderedSql[length=" + sql.length() + ", params=1]")
                .doesNotContain("SELECT", "SECRET_LITERAL_42", "secret-1");
    }
}
