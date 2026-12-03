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

import org.aibi.query.result.Aggregation;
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
