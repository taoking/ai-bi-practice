package org.aibi.query.sql.ast;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;

import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.result.Aggregation;
import org.aibi.query.sqlguard.SqlGuard;
import org.aibi.query.sqlguard.ValidatedSql;
import org.junit.jupiter.api.Test;

class AstTest {

    static final Expr.Column REGION = new Expr.Column("region");
    static final FromItem.TableSource ORDERS = new FromItem.TableSource("sample", "sales_orders");
    static final Predicate NONE = new Predicate.And(List.of());

    @Test
    void paramsTakeTheIrValueTypesOnly() {
        for (Object value : List.of("x", 1L, BigDecimal.ONE, true, LocalDate.of(2026, 1, 1), LocalDateTime.of(2026, 1, 1, 0, 0))) {
            assertThat(new Param(value).value()).isEqualTo(value);
        }
        assertThatThrownBy(() -> new Param(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Param(1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Param(1.5d)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Param(LocalTime.NOON)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Param(new StringBuilder("x"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aParamNeverPrintsItsValue() {
        assertThat(new Param("secret-42")).hasToString("Param[String]");
        assertThat(new Predicate.Compare(REGION, Predicate.Comparison.EQ, new Param("secret-42")).toString())
                .doesNotContain("secret-42");
    }

    @Test
    void identifiersMustBeNonEmptyWithoutNul() {
        assertThatThrownBy(() -> new Expr.Column("")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Expr.Column("a\0")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FromItem.TableSource("", "t")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FromItem.TableSource("s", "\0")).isInstanceOf(IllegalArgumentException.class);
        assertThat(new Expr.Column("a \"b\"; --").name()).isEqualTo("a \"b\"; --");
    }

    @Test
    void aggregatesDoNotNest() {
        Expr sum = new Expr.Aggregate(Aggregation.SUM, REGION);
        assertThatThrownBy(() -> new Expr.Aggregate(Aggregation.MAX, sum)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Expr.Aggregate(Aggregation.COUNT, Expr.AllColumns.INSTANCE))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void ranksOnlyOrderByAGroupByOrSelectedExpressionAndAreNotAggregated() {
        Expr rank = new Expr.DenseRank(new OrderItem(REGION, OrderItem.Direction.ASC));

        assertThat(new Select(List.of(REGION, rank), ORDERS, NONE, List.of(REGION), List.of(), OptionalInt.empty())
                .projections()).containsExactly(REGION, rank);
        assertOnlyNumbersWhatIsGroupedOrSelected(rank);
        assertThatThrownBy(() -> new Expr.Aggregate(Aggregation.MAX, rank)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void longTextsAreOnlyCountedForAGroupByOrSelectedExpressionAndNotAggregated() {
        Expr count = new Expr.LongTextCount(REGION, 256);

        assertThat(new Select(List.of(REGION, count), ORDERS, NONE, List.of(REGION), List.of(), OptionalInt.empty())
                .projections()).containsExactly(REGION, count);
        assertOnlyNumbersWhatIsGroupedOrSelected(count);
        assertThatThrownBy(() -> new Expr.Aggregate(Aggregation.MAX, count)).isInstanceOf(IllegalArgumentException.class);
    }

    /** @param window a window function over the region */
    private static void assertOnlyNumbersWhatIsGroupedOrSelected(Expr window) {
        Expr city = new Expr.Column("city");
        Expr count = new Expr.Aggregate(Aggregation.COUNT, city);
        // Without grouping: the rows of the statement, by a column that is selected.
        assertThat(new Select(List.of(REGION, city, window), ORDERS, NONE, List.of(), List.of(), OptionalInt.empty())
                .projections()).contains(window);
        assertThatThrownBy(() -> new Select(List.of(city, window), ORDERS, NONE, List.of(), List.of(),
                OptionalInt.empty())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Select(List.of(REGION, city, window), ORDERS, NONE, List.of(city), List.of(),
                OptionalInt.empty())).isInstanceOf(IllegalArgumentException.class);
        // An aggregate makes one group of all rows.
        assertThatThrownBy(() -> new Select(List.of(REGION, count, window), ORDERS, NONE, List.of(), List.of(),
                OptionalInt.empty())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void containsNeedsAStringAndInAtLeastOneValue() {
        assertThatThrownBy(() -> new Predicate.Contains(REGION, new Param(1L))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Predicate.In(REGION, List.of(), false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Predicate.Or(List.of())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void selectChecksItsParts() {
        assertThatThrownBy(() -> new Select(List.of(), ORDERS, NONE, List.of(), List.of(), OptionalInt.empty()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Select(List.of(REGION), ORDERS, NONE, List.of(new Expr.Column("city")), List.of(),
                OptionalInt.empty())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Select(List.of(REGION), ORDERS, NONE, List.of(), List.of(), OptionalInt.of(-1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new Select(List.of(REGION), ORDERS, NONE, List.of(), List.of(), OptionalInt.empty()).hasWhere()).isFalse();
        assertThat(new Select(List.of(REGION), ORDERS, new Predicate.IsNull(REGION, false), List.of(), List.of(),
                OptionalInt.empty()).hasWhere()).isTrue();
        // AllColumns (*) cannot mix with other projections, GROUP BY or ORDER BY.
        assertThat(new Select(List.of(Expr.AllColumns.INSTANCE), ORDERS, NONE, List.of(), List.of(),
                OptionalInt.of(0)).projections()).containsExactly(Expr.AllColumns.INSTANCE);
        assertThatThrownBy(() -> new Select(List.of(Expr.AllColumns.INSTANCE, REGION), ORDERS, NONE, List.of(),
                List.of(), OptionalInt.empty())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Select(List.of(Expr.AllColumns.INSTANCE), ORDERS, NONE, List.of(),
                List.of(new OrderItem(REGION, OrderItem.Direction.ASC)), OptionalInt.empty()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void subquerySourceRequiresValidatedSqlAndValidAlias() {
        ValidatedSql pg = new SqlGuard().validate("SELECT 1 AS a", DatabaseKind.POSTGRESQL);
        assertThat(new FromItem.SubquerySource(pg, "t").alias()).isEqualTo("t");
        assertThatThrownBy(() -> new FromItem.SubquerySource(null, "t")).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new FromItem.SubquerySource(pg, "")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FromItem.SubquerySource(pg, "a\0")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void nodesAreImmutable() {
        List<Expr> projections = new ArrayList<>(List.of(REGION));
        List<Param> values = new ArrayList<>(List.of(new Param("a")));
        Select select = new Select(projections, ORDERS, NONE, List.of(), List.of(), OptionalInt.empty());
        Predicate.In in = new Predicate.In(REGION, values, false);

        projections.add(new Expr.Column("city"));
        values.add(new Param("b"));

        assertThat(select.projections()).containsExactly(REGION);
        assertThat(in.values()).hasSize(1);
        assertThatThrownBy(() -> in.values().add(new Param("c"))).isInstanceOf(UnsupportedOperationException.class);
    }
}
