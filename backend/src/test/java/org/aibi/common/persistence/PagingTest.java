package org.aibi.common.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.aibi.common.web.PageQuery;
import org.aibi.common.web.SortField;
import org.junit.jupiter.api.Test;

/** SQL text of {@link Paging}; the behaviour on PostgreSQL is in {@code PersistenceHelpersIT}. */
class PagingTest {

    enum Sort implements SortField {
        NAME;

        @Override
        public String apiName() {
            return "name";
        }

        @Override
        public String column() {
            return "name";
        }
    }

    private static PageQuery query(int page, int size, PageQuery.Direction direction, String q) {
        return new PageQuery(page, size, new PageQuery.Sort(Sort.NAME, direction), q);
    }

    @Test
    void withoutSearchThereIsNoWhereClause() {
        Paging.PagedSql sql = Paging.from("chart", "id, name").build(query(3, 20, PageQuery.Direction.DESC, null));

        assertThat(sql.listSql()).isEqualTo("SELECT id, name FROM chart ORDER BY name DESC, id ASC LIMIT ? OFFSET ?");
        assertThat(sql.listParams()).containsExactly(20, 40L);
        assertThat(sql.countSql()).isEqualTo("SELECT count(*) FROM chart");
        assertThat(sql.countParams()).isEmpty();
    }

    @Test
    void searchOverSeveralColumnsBindsTheEscapedPatternOncePerColumn() {
        Paging.PagedSql sql = Paging.from("app_user", "id")
                .where("enabled = ?", true)
                .search(" 50%_ ", "username", "display_name")
                .build(query(1, 10, PageQuery.Direction.ASC, "50%_"));

        String where = " WHERE (enabled = ?) AND (username ILIKE ? ESCAPE '\\' OR display_name ILIKE ? ESCAPE '\\')";
        assertThat(sql.listSql()).isEqualTo("SELECT id FROM app_user" + where + " ORDER BY name ASC, id ASC LIMIT ? OFFSET ?");
        assertThat(sql.countSql()).isEqualTo("SELECT count(*) FROM app_user" + where);
        assertThat(sql.listParams()).containsExactly(true, "%50\\%\\_%", "%50\\%\\_%", 10, 0L);
        assertThat(sql.countParams()).containsExactly(true, "%50\\%\\_%", "%50\\%\\_%");
    }

    @Test
    void blankSearchAddsNoCondition() {
        Paging.PagedSql sql = Paging.from("t", "id").search("  ", "name").search(null, "name")
                .build(query(1, 10, PageQuery.Direction.ASC, null));

        assertThat(sql.countSql()).isEqualTo("SELECT count(*) FROM t");
    }

    @Test
    void searchNeedsAColumn() {
        assertThatThrownBy(() -> Paging.from("t", "id").search("x")).isInstanceOf(IllegalArgumentException.class);
    }

    /** PR #59 review: a null value is rejected with a clear message instead of a NullPointerException. */
    @Test
    void nullConditionValueIsRejectedClearly() {
        assertThatThrownBy(() -> Paging.from("t", "id").where("owner_id = ?", (Object) null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("IS NULL");
        assertThatThrownBy(() -> Paging.from("t", "id").where("a = ? AND b = ?", 1, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("parameter 2");
        assertThatThrownBy(() -> Paging.from("t", "id").where("a = ?", (Object[]) null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void conditionWithoutParametersIsFine() {
        Paging.PagedSql sql = Paging.from("t", "id").where("owner_id IS NULL")
                .build(query(1, 10, PageQuery.Direction.ASC, null));

        assertThat(sql.countSql()).isEqualTo("SELECT count(*) FROM t WHERE (owner_id IS NULL)");
        assertThat(sql.countParams()).isEmpty();
    }
}
