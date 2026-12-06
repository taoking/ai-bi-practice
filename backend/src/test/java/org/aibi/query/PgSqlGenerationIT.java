package org.aibi.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import tools.jackson.databind.JsonNode;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.SortKey;
import org.aibi.query.ir.Source;
import org.aibi.query.plan.IrSamples;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.QueryResult;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The SQL builder and the PG dialect on the sample PG of US-18 (PRD US-21, ADR-003 "测试要求"), through
 * {@link QueryService} like every endpoint: the golden SQL runs, the filters of {@code expected.json} give the
 * expected totals, "contains" matches {@code %}, {@code _} and {@code !} literally, hostile values match nothing,
 * and the unqualified {@code LOWER} stays {@code pg_catalog.lower} even for an account whose own
 * {@code search_path} puts a hijacking {@code public.lower(varchar)} first (US-14, ADR-006 §5).
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
class PgSqlGenerationIT {

    static final Source.Table ORDERS = new Source.Table("sample", "sales_orders");
    static final ColumnRef ORDER_ID = ColumnRef.of("order_id", DataType.INTEGER);
    static final ColumnRef QUANTITY = ColumnRef.of("quantity", DataType.INTEGER);
    static final ColumnRef AMOUNT = ColumnRef.of("amount", DataType.DECIMAL);
    static final ColumnRef REGION = ColumnRef.of("region", DataType.STRING);
    static final ColumnRef PRODUCT_NAME = ColumnRef.of("product_name", DataType.STRING);
    static final String PROBE_ROLE = "t94_path_probe";
    static final String PROBE_PASSWORD = "probe94-pw";

    static Long reader;
    static Long probe;

    @Autowired
    QueryService queries;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

    @BeforeEach
    void datasources() throws SQLException {
        if (reader == null) {
            reader = save("q94-reader", SamplePg.READER, SamplePg.READER_PASSWORD);
            // CVE-2018-1058: an account whose default search_path puts public first, and a public.lower(varchar)
            // that is a better match for a varchar column than pg_catalog.lower(text). If it were called, both
            // sides of LOWER(col) LIKE LOWER(?) would be 'hijacked' and every row would match.
            SamplePg.asSuperuser(
                    "CREATE ROLE " + PROBE_ROLE + " LOGIN PASSWORD '" + PROBE_PASSWORD + "'",
                    "GRANT USAGE ON SCHEMA sample TO " + PROBE_ROLE,
                    "GRANT SELECT ON ALL TABLES IN SCHEMA sample TO " + PROBE_ROLE,
                    "ALTER ROLE " + PROBE_ROLE + " SET search_path = public, pg_catalog",
                    "CREATE OR REPLACE FUNCTION public.lower(varchar) RETURNS text LANGUAGE sql AS $$ SELECT 'hijacked'::text $$");
            probe = save("q94-path-probe", PROBE_ROLE, PROBE_PASSWORD);
        }
    }

    @AfterAll
    static void dropProbe() throws SQLException {
        if (probe != null) {
            SamplePg.asSuperuser("DROP FUNCTION IF EXISTS public.lower(varchar)", "DROP OWNED BY " + PROBE_ROLE,
                    "DROP ROLE IF EXISTS " + PROBE_ROLE);
        }
    }

    long save(String name, String username, String password) {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, 'POSTGRESQL', ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), now(), now())
                RETURNING id""")
                .params(name, SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, username, cipher.encrypt(password),
                        TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    QueryResult run(QueryIr ir) {
        return queries.run(ir, new QueryContext(1, Role.EDITOR, QueryEntry.CHART_DATA));
    }

    /** {@code COUNT(order_id), SUM(quantity), SUM(amount)} of the orders matching {@code filter}. */
    QueryIr totals(long datasource, Condition filter) {
        return new QueryIr(datasource, ORDERS, new Projection.Aggregated(List.of(), List.of(
                new Projection.Measure(ORDER_ID, Aggregation.COUNT), new Projection.Measure(QUANTITY, Aggregation.SUM),
                new Projection.Measure(AMOUNT, Aggregation.SUM))), filter, List.of(), 1);
    }

    /** Totals as {@code orders|quantity|amount}, the amount without trailing zeros. */
    static String totalsOf(QueryResult result) {
        List<Object> row = result.rows().getFirst();
        Object amount = row.get(2) == null ? BigDecimal.ZERO : row.get(2);
        Object quantity = row.get(1) == null ? 0L : row.get(1);
        return row.get(0) + "|" + quantity + "|" + ((BigDecimal) amount).stripTrailingZeros().toPlainString();
    }

    static String totalsOf(JsonNode expected) {
        return expected.get("orders").asLong() + "|" + expected.get("quantity").asLong() + "|"
                + new BigDecimal(expected.get("amount").asString()).stripTrailingZeros().toPlainString();
    }

    // ---- the golden SQL runs ---------------------------------------------------------------------

    static List<String> samplesOnTheSampleSchema() {
        return IrSamples.names().stream().filter(n -> !n.equals("identifier-quoting")).toList();
    }

    @ParameterizedTest
    @MethodSource("samplesOnTheSampleSchema")
    void everySampleIrRunsOnPg(String name) {
        QueryIr ir = IrSamples.load(name, reader, DatabaseKind.POSTGRESQL);

        QueryResult result = run(ir);

        if (ir.projection() instanceof Projection.AllColumns) {
            assertThat(result.columns()).isNotEmpty();
        } else {
            assertThat(result.columns()).hasSize(ir.projection().outputs().size());
        }
        assertThat(result.rowCount()).isLessThanOrEqualTo(ir.limit());
    }

    /** Odd names are quoted, not interpreted: the table does not exist, and that is all that happens. */
    @Test
    void oddIdentifiersOnlyNameThingsThatDoNotExist() {
        QueryIr ir = IrSamples.load("identifier-quoting", reader);

        assertThatThrownBy(() -> run(ir))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED))
                .rootCause().hasMessageContaining("order` table").hasMessageContaining("does not exist");
        assertThat(ordersInTable()).isEqualTo(expected().get("sales_orders").get("totals").get("orders").asLong());
    }

    // ---- filters against expected.json (US-18) ---------------------------------------------------

    /** {@code filters} and the date comparisons of {@code date_filters}, values bound with their types (#96). */
    static List<JsonNode> expectedFilters() {
        return SampleExpected.allFilters();
    }

    @ParameterizedTest(name = "{index} {0}")
    @MethodSource("expectedFilters")
    void filtersMatchTheSampleExpectations(JsonNode filter) {
        assertThat(totalsOf(run(totals(reader, SampleExpected.condition(filter))))).as(filter.get("name").asString())
                .isEqualTo(totalsOf(filter));
    }

    @Test
    void neAndNotInAreTheComplementForANonNullColumn() {
        JsonNode totals = expected().get("sales_orders").get("totals");
        long all = totals.get("orders").asLong();
        long east = expectedFilter("region_eq_east").get("orders").asLong();
        long eastOrNorth = expectedFilter("region_in_east_north").get("orders").asLong();

        QueryResult ne = run(totals(reader, new Condition.Compare(REGION, Condition.Operator.NE, "华东")));
        QueryResult notIn = run(totals(reader, new Condition.In(REGION, List.of("华东", "华北"), true)));

        assertThat(ne.rows().getFirst().get(0)).isEqualTo(all - east);
        assertThat(notIn.rows().getFirst().get(0)).isEqualTo(all - eastOrNorth);
    }

    // ---- contains: escaping (ADR-003 rule 5) -----------------------------------------------------

    @Test
    void containsMatchesWildcardsAndTheEscapeCharacterLiterally() {
        assertThat(productsContaining("50%")).containsExactly("50% 折扣券");
        assertThat(productsContaining("%")).containsExactly("100%_纯棉 T恤", "50% 折扣券");
        assertThat(productsContaining("_")).containsExactly("100%_纯棉 T恤", "snake_case 贴纸");
        assertThat(productsContaining("snake_case")).containsExactly("snake_case 贴纸");
        assertThat(productsContaining("!")).isEmpty();
        assertThat(productsContaining("MOUSE")).containsExactly("Mouse \"Swift\"");
        assertThat(productsContaining("c:\\DATA")).containsExactly("路径 C:\\data 收纳盒");
    }

    /** Product names of the orders whose name contains {@code text}, ascending. */
    List<String> productsContaining(String text) {
        QueryIr ir = new QueryIr(reader, ORDERS,
                new Projection.Aggregated(List.of(Projection.Dimension.of(PRODUCT_NAME)), List.of()),
                new Condition.Contains(PRODUCT_NAME, text), List.of(SortKey.asc(0)), 100);
        return run(ir).rows().stream().map(r -> (String) r.get(0)).toList();
    }

    // ---- injection (PRD US-21) -------------------------------------------------------------------

    @Test
    void hostileValuesOnlyMatchThemselves() {
        long before = ordersInTable();

        for (String hostile : List.of("' OR 1=1 --", "\"; DROP TABLE x; --", "'; DELETE FROM sample.feedback; --",
                "华东' OR '1'='1", "\\' OR 1=1 #", "?", "$1")) {
            assertThat(run(totals(reader, new Condition.Compare(REGION, Condition.Operator.EQ, hostile)))
                    .rows().getFirst().getFirst()).as("EQ %s", hostile).isEqualTo(0L);
            assertThat(run(totals(reader, new Condition.Contains(PRODUCT_NAME, hostile)))
                    .rows().getFirst().getFirst()).as("CONTAINS %s", hostile).isEqualTo(0L);
            assertThat(run(totals(reader, new Condition.In(REGION, List.of(hostile, "nowhere"), false)))
                    .rows().getFirst().getFirst()).as("IN %s", hostile).isEqualTo(0L);
        }
        assertThat(run(IrSamples.load("injection-values", reader)).rows()).containsExactly(List.of(0L));
        assertThat(ordersInTable()).isEqualTo(before);
    }

    // ---- nulls last in both directions (US-22) ---------------------------------------------------

    @Test
    void nullsSortLastAscendingAndDescending() {
        ColumnRef manager = ColumnRef.of("manager", DataType.STRING);
        for (SortKey sort : List.of(SortKey.asc(0), SortKey.desc(0))) {
            QueryIr ir = new QueryIr(reader, new Source.Table("sample", "regions"), new Projection.Detail(List.of(manager)),
                    Condition.none(), List.of(sort), 10);

            List<List<Object>> rows = run(ir).rows();

            assertThat(rows).hasSize(5);
            assertThat(rows.getLast().getFirst()).as(sort.direction().name()).isNull();
            assertThat(rows.getFirst().getFirst()).isNotNull();
        }
    }

    // ---- search_path: CONTAINS calls pg_catalog.lower (US-14, ADR-006 §5, #33) -------------------

    @Test
    void containsCallsTheSystemLowerEvenWhenTheAccountPrefersPublic() throws SQLException {
        // Control: without our session settings the trap works, every row "contains" anything.
        try (Connection raw = SamplePg.raw(PROBE_ROLE, PROBE_PASSWORD); Statement s = raw.createStatement();
             ResultSet rs = s.executeQuery("SELECT count(*) FROM sample.sales_orders"
                     + " WHERE lower(product_name) LIKE lower('%no-such-product%'::varchar)")) {
            rs.next();
            assertThat(rs.getLong(1)).isEqualTo(ordersInTable());
        }

        QueryResult none = run(totals(probe, new Condition.Contains(PRODUCT_NAME, "no-such-product")));
        QueryResult mouse = run(totals(probe, new Condition.Contains(PRODUCT_NAME, "mouse")));

        assertThat(none.rows().getFirst().getFirst()).isEqualTo(0L);
        assertThat(totalsOf(mouse)).isEqualTo(totalsOf(expectedFilter("product_name_contains_lowercase_mouse")));
    }

    // ---- helpers ---------------------------------------------------------------------------------

    long ordersInTable() {
        try (Connection raw = SamplePg.raw(SamplePg.SUPERUSER, SamplePg.SUPERUSER_PASSWORD);
             Statement s = raw.createStatement(); ResultSet rs = s.executeQuery("SELECT count(*) FROM sample.sales_orders")) {
            rs.next();
            return rs.getLong(1);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    static JsonNode expectedFilter(String name) {
        return SampleExpected.filter(name);
    }

    static JsonNode expected() {
        return SampleExpected.root();
    }
}
