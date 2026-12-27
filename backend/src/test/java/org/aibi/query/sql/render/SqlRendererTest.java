package org.aibi.query.sql.render;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;

import org.aibi.common.error.ErrorCode;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.sql.ast.Expr;
import org.aibi.query.sql.ast.FromItem;
import org.aibi.query.sql.ast.OrderItem;
import org.aibi.query.sql.ast.Param;
import org.aibi.query.sql.ast.Predicate;
import org.aibi.query.sql.ast.Select;
import org.aibi.query.sql.dialect.Dialect;
import org.aibi.query.sql.dialect.DialectCapabilities;
import org.aibi.query.sql.dialect.MariaDbDialect;
import org.aibi.query.sql.dialect.MysqlDialect;
import org.aibi.query.sql.dialect.PostgresDialect;
import org.aibi.query.sqlguard.SqlGuard;
import org.aibi.query.sqlguard.ValidatedSql;
import org.junit.jupiter.api.Test;

/** Each AST node rendered on its own (ADR-003 "测试要求"); whole statements are in the golden files. */
class SqlRendererTest {

    static final Dialect PG = PostgresDialect.INSTANCE;
    static final Expr.Column REGION = new Expr.Column("region");
    static final Expr.Column AMOUNT = new Expr.Column("amount");
    static final FromItem.TableSource ORDERS = new FromItem.TableSource("sample", "sales_orders");
    static final Predicate NONE = new Predicate.And(List.of());

    static Select select(List<Expr> projections, Predicate where) {
        return new Select(projections, ORDERS, where, List.of(), List.of(), OptionalInt.empty());
    }

    static String predicate(Predicate predicate, List<Object> params) {
        return SqlRenderer.predicate(predicate, PG, params);
    }

    // ---- expressions ---------------------------------------------------------------------------

    @Test
    void aggregates() {
        assertThat(SqlRenderer.expression(new Expr.Aggregate(Aggregation.SUM, AMOUNT), PG)).isEqualTo("SUM(\"amount\")");
        assertThat(SqlRenderer.expression(new Expr.Aggregate(Aggregation.AVG, AMOUNT), PG)).isEqualTo("AVG(\"amount\")");
        assertThat(SqlRenderer.expression(new Expr.Aggregate(Aggregation.MIN, AMOUNT), PG)).isEqualTo("MIN(\"amount\")");
        assertThat(SqlRenderer.expression(new Expr.Aggregate(Aggregation.MAX, AMOUNT), PG)).isEqualTo("MAX(\"amount\")");
        assertThat(SqlRenderer.expression(new Expr.Aggregate(Aggregation.COUNT, REGION), PG)).isEqualTo("COUNT(\"region\")");
        assertThat(SqlRenderer.expression(new Expr.Aggregate(Aggregation.COUNT_DISTINCT, REGION), PG))
                .isEqualTo("COUNT(DISTINCT \"region\")");
    }

    @Test
    void timeBucketsGoThroughTheDialect() {
        Expr bucket = new Expr.TimeBucket(new Expr.Column("order_date"), TimeGrain.MONTH);
        Dialect truncating = new FixedDialect() {
            @Override
            public String renderTimeBucket(String expression, TimeGrain grain) {
                return "trunc_" + grain.name().toLowerCase() + "(" + expression + ")";
            }
        };

        assertThat(SqlRenderer.expression(bucket, truncating)).isEqualTo("trunc_month(\"order_date\")");
        assertThat(SqlRenderer.expression(bucket, PG)).isEqualTo(PG.renderTimeBucket("\"order_date\"", TimeGrain.MONTH));
    }

    /** Nulls last as in ORDER BY; MySQL needs its ANY_VALUE form for a time bucket here, too (ONLY_FULL_GROUP_BY). */
    @Test
    void denseRanksOrderLikeGroupedSortKeys() {
        Expr region = new Expr.DenseRank(new OrderItem(REGION, OrderItem.Direction.ASC));
        Expr day = new Expr.DenseRank(new OrderItem(
                new Expr.TimeBucket(new Expr.Column("d"), TimeGrain.DAY), OrderItem.Direction.DESC));

        assertThat(SqlRenderer.expression(region, PG)).isEqualTo("DENSE_RANK() OVER (ORDER BY \"region\" ASC NULLS LAST)");
        assertThat(SqlRenderer.expression(region, MysqlDialect.INSTANCE))
                .isEqualTo("DENSE_RANK() OVER (ORDER BY `region` IS NULL, `region` ASC)");
        assertThat(SqlRenderer.expression(day, MysqlDialect.INSTANCE))
                .isEqualTo("DENSE_RANK() OVER (ORDER BY ANY_VALUE(DATE(`d`)) IS NULL, DATE(`d`) DESC)");
        assertThat(SqlRenderer.expression(day, MariaDbDialect.INSTANCE))
                .isEqualTo("DENSE_RANK() OVER (ORDER BY DATE(`d`) IS NULL, DATE(`d`) DESC)");
    }

    @Test
    void longTextsAreCountedAmongAllGroups() {
        Expr count = new Expr.LongTextCount(REGION, 256);

        for (Dialect dialect : List.of(MysqlDialect.INSTANCE, MariaDbDialect.INSTANCE)) {
            assertThat(SqlRenderer.expression(count, dialect))
                    .isEqualTo("COUNT(CASE WHEN CHAR_LENGTH(`region`) > 256 THEN 1 END) OVER ()");
        }
    }

    // ---- predicates: values only as ? (ADR-003 rule 1) -----------------------------------------

    @Test
    void comparisons() {
        List<Object> params = new ArrayList<>();
        String sql = predicate(new Predicate.And(List.of(
                new Predicate.Compare(REGION, Predicate.Comparison.EQ, new Param("a")),
                new Predicate.Compare(REGION, Predicate.Comparison.NE, new Param("b")),
                new Predicate.Compare(AMOUNT, Predicate.Comparison.GT, new Param(1L)),
                new Predicate.Compare(AMOUNT, Predicate.Comparison.GTE, new Param(new BigDecimal("2.5"))),
                new Predicate.Compare(AMOUNT, Predicate.Comparison.LT, new Param(3L)),
                new Predicate.Compare(AMOUNT, Predicate.Comparison.LTE, new Param(4L)))), params);

        assertThat(sql).isEqualTo("(\"region\" = ? AND \"region\" <> ? AND \"amount\" > ? AND \"amount\" >= ?"
                + " AND \"amount\" < ? AND \"amount\" <= ?)");
        assertThat(params).containsExactly("a", "b", 1L, new BigDecimal("2.5"), 3L, 4L);
    }

    @Test
    void betweenInAndNotIn() {
        List<Object> params = new ArrayList<>();
        assertThat(predicate(new Predicate.Between(new Expr.Column("d"), new Param(LocalDate.of(2026, 1, 1)),
                new Param(LocalDate.of(2026, 1, 31))), params)).isEqualTo("\"d\" BETWEEN ? AND ?");
        assertThat(predicate(new Predicate.In(REGION, List.of(new Param("a"), new Param("b")), false), params))
                .isEqualTo("\"region\" IN (?, ?)");
        assertThat(predicate(new Predicate.In(AMOUNT, List.of(new Param(1L)), true), params))
                .isEqualTo("\"amount\" NOT IN (?)");
        assertThat(params).containsExactly(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 31), "a", "b", 1L);
    }

    @Test
    void containsBindsTheEscapedPattern() {
        List<Object> params = new ArrayList<>();

        assertThat(predicate(new Predicate.Contains(new Expr.Column("product_name"), new Param("50%_!")), params))
                .isEqualTo("LOWER(\"product_name\") LIKE LOWER(?) ESCAPE '!'");
        assertThat(params).containsExactly("%50!%!_!!%");
    }

    @Test
    void nullChecks() {
        List<Object> params = new ArrayList<>();
        assertThat(predicate(new Predicate.IsNull(REGION, false), params)).isEqualTo("\"region\" IS NULL");
        assertThat(predicate(new Predicate.IsNull(REGION, true), params)).isEqualTo("\"region\" IS NOT NULL");
        assertThat(params).isEmpty();
    }

    @Test
    void junctionsAndNegation() {
        Predicate a = new Predicate.IsNull(REGION, false);
        Predicate b = new Predicate.IsNull(AMOUNT, true);
        List<Object> params = new ArrayList<>();

        assertThat(predicate(new Predicate.And(List.of()), params)).isEqualTo("TRUE");
        assertThat(predicate(new Predicate.And(List.of(a)), params)).isEqualTo("\"region\" IS NULL");
        assertThat(predicate(new Predicate.Or(List.of(a)), params)).isEqualTo("\"region\" IS NULL");
        assertThat(predicate(new Predicate.Or(List.of(a, new Predicate.And(List.of(a, b)))), params))
                .isEqualTo("(\"region\" IS NULL OR (\"region\" IS NULL AND \"amount\" IS NOT NULL))");
        assertThat(predicate(new Predicate.Not(new Predicate.Or(List.of(a, b))), params))
                .isEqualTo("NOT ((\"region\" IS NULL OR \"amount\" IS NOT NULL))");
        assertThat(predicate(new Predicate.Not(a), params)).isEqualTo("NOT (\"region\" IS NULL)");
    }

    // ---- the statement -------------------------------------------------------------------------

    @Test
    void clausesInOrder() {
        Expr sum = new Expr.Aggregate(Aggregation.SUM, AMOUNT);
        Select select = new Select(List.of(REGION, sum), ORDERS,
                new Predicate.Compare(REGION, Predicate.Comparison.NE, new Param("x")), List.of(REGION),
                List.of(new OrderItem(sum, OrderItem.Direction.DESC), new OrderItem(REGION, OrderItem.Direction.ASC)),
                OptionalInt.of(11));

        RenderedSql sql = SqlRenderer.render(select, PG);

        assertThat(sql.sql()).isEqualTo("SELECT \"region\", SUM(\"amount\") FROM \"sample\".\"sales_orders\""
                + " WHERE \"region\" <> ? GROUP BY \"region\""
                + " ORDER BY SUM(\"amount\") DESC NULLS LAST, \"region\" ASC NULLS LAST LIMIT 11");
        assertThat(sql.params()).containsExactly("x");
    }

    /** #97: MySQL needs the grouped-expression form for a sorted time bucket, not for columns or aggregates. */
    @Test
    void onlyGroupedExpressionsTakeTheGroupedNullsLastForm() {
        Expr bucket = new Expr.TimeBucket(new Expr.Column("order_date"), TimeGrain.MONTH);
        Expr sum = new Expr.Aggregate(Aggregation.SUM, AMOUNT);
        Dialect marking = new FixedDialect() {
            @Override
            public String renderNullsLast(String expression, OrderItem.Direction direction) {
                return "plain(" + expression + ")";
            }

            @Override
            public String renderGroupedNullsLast(String expression, OrderItem.Direction direction) {
                return "grouped(" + expression + ")";
            }
        };
        List<OrderItem> orderBy = List.of(new OrderItem(bucket, OrderItem.Direction.ASC),
                new OrderItem(REGION, OrderItem.Direction.ASC), new OrderItem(sum, OrderItem.Direction.DESC));

        Select grouped = new Select(List.of(bucket, REGION, sum), ORDERS, NONE, List.of(bucket, REGION), orderBy,
                OptionalInt.empty());
        Select ungrouped = new Select(List.of(bucket), ORDERS, NONE, List.of(), List.of(orderBy.getFirst()),
                OptionalInt.empty());

        String month = PG.renderTimeBucket("\"order_date\"", TimeGrain.MONTH);
        assertThat(SqlRenderer.render(grouped, marking).sql()).endsWith(
                " ORDER BY grouped(" + month + "), plain(\"region\"), plain(SUM(\"amount\"))");
        assertThat(SqlRenderer.render(ungrouped, marking).sql()).endsWith(" ORDER BY plain(" + month + ")");
        assertThat(SqlRenderer.render(grouped, MysqlDialect.INSTANCE).sql()).endsWith(" ORDER BY"
                + " ANY_VALUE(CAST(DATE_FORMAT(`order_date`, '%Y-%m-01') AS DATE)) IS NULL,"
                + " CAST(DATE_FORMAT(`order_date`, '%Y-%m-01') AS DATE) ASC, `region` IS NULL, `region` ASC,"
                + " SUM(`amount`) IS NULL, SUM(`amount`) DESC");
    }

    @Test
    void optionalClausesAreLeftOut() {
        assertThat(SqlRenderer.render(select(List.of(REGION), NONE), PG).sql())
                .isEqualTo("SELECT \"region\" FROM \"sample\".\"sales_orders\"");
    }

    @Test
    void schemaAndTableAreQuotedSeparately() {
        Select select = new Select(List.of(REGION), new FromItem.TableSource("a.b", "c\"d"), NONE, List.of(), List.of(),
                OptionalInt.empty());

        assertThat(SqlRenderer.render(select, PG).sql()).isEqualTo("SELECT \"region\" FROM \"a.b\".\"c\"\"d\"");
    }

    @Test
    void subquerySourceRendersWithQuotedAliasAndEnforcesMatchingDialect() {
        SqlGuard guard = new SqlGuard();
        ValidatedSql pgSql = guard.validate("SELECT region, amount FROM \"sample\".\"sales_orders\";", DatabaseKind.POSTGRESQL);
        ValidatedSql mysqlSql = guard.validate("SELECT region, amount FROM sales_orders;", DatabaseKind.MYSQL);

        Select pgSelect = new Select(List.of(REGION), new FromItem.SubquerySource(pgSql, "t"),
                new Predicate.Compare(REGION, Predicate.Comparison.EQ, new Param("华东")),
                List.of(), List.of(), OptionalInt.of(101));
        RenderedSql pgRendered = SqlRenderer.render(pgSelect, PG);
        assertThat(pgRendered.sql()).isEqualTo(
                "SELECT \"region\" FROM (SELECT region, amount FROM \"sample\".\"sales_orders\") AS \"t\" WHERE \"region\" = ? LIMIT 101");
        assertThat(pgRendered.params()).containsExactly("华东");

        Select mysqlSelect = new Select(List.of(Expr.AllColumns.INSTANCE), new FromItem.SubquerySource(mysqlSql, "t"),
                NONE, List.of(), List.of(), OptionalInt.of(0));
        RenderedSql mysqlRendered = SqlRenderer.render(mysqlSelect, MysqlDialect.INSTANCE);
        assertThat(mysqlRendered.sql()).isEqualTo(
                "SELECT * FROM (SELECT region, amount FROM sales_orders) AS `t` LIMIT 0");
        assertThat(mysqlRendered.params()).isEmpty();

        // ADR-003 rule 3: rendering a ValidatedSql under a different dialect must throw.
        assertThatThrownBy(() -> SqlRenderer.render(pgSelect, MysqlDialect.INSTANCE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("POSTGRESQL").hasMessageContaining("MYSQL");
        assertThatThrownBy(() -> SqlRenderer.render(mysqlSelect, PG))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("MYSQL").hasMessageContaining("POSTGRESQL");
    }

    /** ADR-003 rules 3 and 9, checked on the output even if a dialect gets them wrong. */
    @Test
    void outputWithASemicolonOrAStrayPlaceholderIsRejected() {
        Dialect semicolon = new FixedDialect() {
            @Override
            public String renderLimit(int rows) {
                return "LIMIT " + rows + "; DELETE FROM t";
            }
        };
        Dialect strayPlaceholder = new FixedDialect() {
            @Override
            public String renderBoolean(boolean value) {
                return "? IS NULL";
            }
        };
        Select limited = new Select(List.of(REGION), ORDERS, NONE, List.of(), List.of(), OptionalInt.of(1));
        Select alwaysTrue = select(List.of(REGION), new Predicate.Or(List.of(NONE)));

        assertThatThrownBy(() -> SqlRenderer.render(limited, semicolon)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("semicolon");
        assertThatThrownBy(() -> SqlRenderer.render(alwaysTrue, strayPlaceholder))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("1 placeholders but 0 parameters");
        // In identifiers they are just characters.
        assertThat(SqlRenderer.render(select(List.of(new Expr.Column("a;b?")), NONE), PG).sql())
                .isEqualTo("SELECT \"a;b?\" FROM \"sample\".\"sales_orders\"");
    }

    /** PostgreSQL with single methods overridden, for renderer tests. */
    static class FixedDialect implements Dialect {
        @Override
        public DatabaseKind kind() {
            return PG.kind();
        }

        @Override
        public String quoteIdentifier(String identifier) {
            return PG.quoteIdentifier(identifier);
        }

        @Override
        public String renderLimit(int rows) {
            return PG.renderLimit(rows);
        }

        @Override
        public String renderTimeBucket(String expression, TimeGrain grain) {
            return PG.renderTimeBucket(expression, grain);
        }

        @Override
        public String renderAsText(String expression, DataType dataType) {
            return PG.renderAsText(expression, dataType);
        }

        @Override
        public char likeEscape() {
            return PG.likeEscape();
        }

        @Override
        public String renderContainsIgnoreCase(String expression) {
            return PG.renderContainsIgnoreCase(expression);
        }

        @Override
        public String containsPattern(String text) {
            return PG.containsPattern(text);
        }

        @Override
        public String renderNullsLast(String expression, OrderItem.Direction direction) {
            return PG.renderNullsLast(expression, direction);
        }

        @Override
        public String renderKeyRules(List<Key> keys) {
            return PG.renderKeyRules(keys);
        }

        @Override
        public String renderBoolean(boolean value) {
            return PG.renderBoolean(value);
        }

        @Override
        public ErrorCode mapError(SQLException e) {
            return PG.mapError(e);
        }

        @Override
        public DialectCapabilities capabilities() {
            return PG.capabilities();
        }
    }
}
