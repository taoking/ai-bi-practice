package org.aibi.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.query.exec.ExecutionResult;
import org.aibi.query.exec.QueryExecutor;
import org.aibi.query.exec.QueryFailedDetails;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.SortKey;
import org.aibi.query.ir.Source;
import org.aibi.query.policy.QueryPolicy;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.QueryResult;
import org.aibi.query.sql.render.RenderedSql;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * The query pipeline end to end with the real beans (PRD US-20, 架构 §2.6.2 steps 3-7): IRs built by hand (the
 * spec → IR step is Sprint 3) run through {@link QueryService} on the sample PG of US-18, saved as datasources in
 * the metadata database like the real ones, with encrypted passwords.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class QueryPipelineIT {

    static final Path EXPECTED = Path.of("..", "sample-data", "expected", "expected.json");
    static final Source.Table ORDERS = new Source.Table("sample", "sales_orders");
    static final Source.Table REGIONS = new Source.Table("sample", "regions");
    static final ColumnRef ORDER_ID = ColumnRef.of("order_id", DataType.INTEGER);
    static final ColumnRef ORDER_DATE = ColumnRef.of("order_date", DataType.DATE);
    static final ColumnRef PAID_AT = new ColumnRef("paid_at", DataType.DATETIME, true);
    static final ColumnRef REGION = ColumnRef.of("region", DataType.STRING);
    static final ColumnRef QUANTITY = ColumnRef.of("quantity", DataType.INTEGER);
    static final ColumnRef UNIT_PRICE = ColumnRef.of("unit_price", DataType.DECIMAL);
    static final ColumnRef AMOUNT = ColumnRef.of("amount", DataType.DECIMAL);
    static final ColumnRef IS_PAID = ColumnRef.of("is_paid", DataType.BOOLEAN);
    static final ColumnRef REGION_CODE = ColumnRef.of("region_code", DataType.STRING);
    static final ColumnRef MANAGER = ColumnRef.of("manager", DataType.STRING);

    static Long utcDatasource;
    static Long shanghaiDatasource;

    @Autowired
    QueryService queries;

    @Autowired
    QueryExecutor executor;

    @Autowired
    DatasourceCatalog catalog;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

    @MockitoSpyBean
    QueryPolicy policy;

    @BeforeEach
    void datasources() {
        if (utcDatasource == null) {
            utcDatasource = saveReader("q92-utc", "UTC");
            shanghaiDatasource = saveReader("q92-shanghai", "Asia/Shanghai");
        }
    }

    /** A saved datasource for the read-only sample account, as {@code POST /api/datasources} would store it. */
    long saveReader(String name, String timezone) {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, 'POSTGRESQL', ?, ?, ?, ?, ?, ?, 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), now(), now())
                RETURNING id""")
                .params(name, SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER,
                        cipher.encrypt(SamplePg.READER_PASSWORD), timezone, TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    static QueryContext ctx(QueryEntry entry) {
        return new QueryContext(1, Role.EDITOR, entry);
    }

    // ---- results ---------------------------------------------------------------------------------

    @Test
    void aggregationByRegionMatchesTheSampleExpectations() {
        QueryIr ir = new QueryIr(utcDatasource, ORDERS,
                new Projection.Aggregated(List.of(Projection.Dimension.of(REGION)),
                        List.of(new Projection.Measure(ORDER_ID, Aggregation.COUNT),
                                new Projection.Measure(QUANTITY, Aggregation.SUM),
                                new Projection.Measure(AMOUNT, Aggregation.SUM))),
                Condition.none(), List.of(SortKey.asc(0)), 1000);

        QueryResult result = queries.run(ir, ctx(QueryEntry.CHART_DATA));

        verify(policy, times(1)).apply(any(), any());
        List<String> expectedRows = new ArrayList<>();
        for (JsonNode row : expected().get("sales_orders").get("by_region")) {
            expectedRows.add(row.get("region").asString() + "|" + row.get("orders").asLong() + "|"
                    + row.get("quantity").asLong() + "|" + new BigDecimal(row.get("amount").asString()).stripTrailingZeros());
        }
        List<String> actualRows = result.rows().stream().map(r -> r.get(0) + "|" + r.get(1) + "|" + r.get(2) + "|"
                + ((BigDecimal) r.get(3)).stripTrailingZeros()).toList();
        assertThat(actualRows).containsExactlyInAnyOrderElementsOf(expectedRows);
        assertThat(result.truncated()).isFalse();
        assertThat(result.columns()).extracting(c -> c.dataType())
                .containsExactly(DataType.STRING, DataType.INTEGER, DataType.INTEGER, DataType.DECIMAL);
    }

    @Test
    void detailRowsHaveTheJavaTypesOfTheirSystemTypes() {
        QueryIr ir = new QueryIr(utcDatasource, ORDERS,
                new Projection.Detail(List.of(ORDER_ID, ORDER_DATE, PAID_AT, REGION, UNIT_PRICE, IS_PAID)),
                new Condition.IsNull(PAID_AT, true), List.of(SortKey.asc(0)), 1);

        List<Object> row = queries.run(ir, ctx(QueryEntry.DATASET_PREVIEW)).rows().getFirst();

        assertThat(row.get(0)).isInstanceOf(Long.class);
        assertThat(row.get(1)).isInstanceOf(LocalDate.class);
        assertThat(row.get(2)).isInstanceOf(LocalDateTime.class);
        assertThat(row.get(3)).isInstanceOf(String.class);
        assertThat(row.get(4)).isInstanceOf(BigDecimal.class);
        assertThat(row.get(5)).isInstanceOf(Boolean.class);
    }

    @Test
    void timeZoneAwareValuesAreReadInTheDatasourceZone() {
        QueryIr utc = new QueryIr(utcDatasource, ORDERS, new Projection.Detail(List.of(ORDER_ID, PAID_AT)),
                new Condition.IsNull(PAID_AT, true), List.of(SortKey.asc(0)), 5);
        QueryIr shanghai = new QueryIr(shanghaiDatasource, utc.source(), utc.projection(), utc.filter(), utc.sorts(), 5);

        List<List<Object>> inUtc = queries.run(utc, ctx(QueryEntry.CHART_DATA)).rows();
        List<List<Object>> inShanghai = queries.run(shanghai, ctx(QueryEntry.CHART_DATA)).rows();

        assertThat(inShanghai).hasSize(5);
        for (int i = 0; i < 5; i++) {
            assertThat(inShanghai.get(i).get(0)).isEqualTo(inUtc.get(i).get(0));
            assertThat(inShanghai.get(i).get(1)).isEqualTo(((LocalDateTime) inUtc.get(i).get(1)).plusHours(8));
        }
    }

    // ---- limit and truncation (US-25) ------------------------------------------------------------

    @Test
    void oneExtraRowTellsWhetherTheResultWasTruncated() {
        // sample.regions has 5 rows (US-18); manager is NULL for one of them and sorts last.
        assertThat(regions(5).truncated()).isFalse();
        assertThat(regions(5).rowCount()).isEqualTo(5);
        assertThat(regions(5).rows().getLast().get(1)).isNull();
        assertThat(regions(4).truncated()).isTrue();
        assertThat(regions(4).rowCount()).isEqualTo(4);
        assertThat(regions(0).truncated()).isTrue();
        assertThat(regions(0).rowCount()).isZero();
    }

    QueryResult regions(int limit) {
        QueryIr ir = new QueryIr(utcDatasource, REGIONS, new Projection.Detail(List.of(REGION_CODE, MANAGER)),
                Condition.none(), List.of(SortKey.asc(1)), limit);
        return queries.run(ir, ctx(QueryEntry.TABLE_PREVIEW));
    }

    // ---- filters bind values (ADR-003 rule 1) ----------------------------------------------------

    @Test
    void filterValuesAreBoundNotSpliced(CapturedOutput output) {
        String hostile = "华东' OR '1'='1";
        QueryIr ir = new QueryIr(utcDatasource, ORDERS,
                new Projection.Aggregated(List.of(), List.of(new Projection.Measure(ORDER_ID, Aggregation.COUNT))),
                new Condition.Compare(REGION, Condition.Operator.EQ, hostile), List.of(), 1);

        QueryResult result = queries.run(ir, ctx(QueryEntry.FIELD_VALUES));

        assertThat(result.rows()).containsExactly(List.of(0L));
        String executed = output.getAll().lines().filter(l -> l.contains("query.executed")).reduce("", (a, b) -> b);
        assertThat(executed).containsPattern(
                "query\\.executed entry=FIELD_VALUES datasourceId=" + utcDatasource
                        + " sourceKind=TABLE datasetId=- chartId=- dashboardId=- durationMs=\\d+"
                        + " rowCount=1 truncated=false paramCount=1 sqlLength=[1-9]\\d* sqlSha256=[0-9a-f]{16}");
        // PRD §2.9, CR-004: no SQL text or parameter values in the log.
        assertThat(executed).doesNotContain("sql=", "WHERE", "SELECT", "sales_orders");
        assertThat(output.getAll()).doesNotContain("OR '1'='1", "OR \\u00271\\u0027");
    }

    // ---- execution goes through ReadOnlySession (架构 §2.7.2) --------------------------------------

    @Test
    void theStatementRunsReadOnlyWithTheGivenTimeout() {
        DatasourceHandle handle = catalog.find(utcDatasource).orElseThrow();
        List<Projection.Output> twoStrings = new Projection.Detail(
                List.of(ColumnRef.of("ro", DataType.STRING), ColumnRef.of("timeout", DataType.STRING))).outputs();

        ExecutionResult result = executor.execute(handle,
                new RenderedSql("SELECT current_setting('transaction_read_only'), current_setting('statement_timeout')",
                        List.of()), twoStrings, 1, Duration.ofSeconds(17), Role.EDITOR, null);

        assertThat(result.rows()).containsExactly(List.of("on", "17s"));
    }

    @Test
    void aStatementOverTheTimeoutIsCanceledAsQueryTimeout() {
        DatasourceHandle handle = catalog.find(utcDatasource).orElseThrow();
        List<Projection.Output> count = new Projection.Detail(List.of(ColumnRef.of("n", DataType.INTEGER))).outputs();

        assertThatThrownBy(() -> executor.execute(handle, new RenderedSql("SELECT count(*) FROM pg_sleep(?)", List.of(3L)),
                count, 1, Duration.ofMillis(300), Role.EDITOR, null))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.QUERY_TIMEOUT));
    }

    @Test
    void otherDatabaseErrorsAreQueryFailedWithTheTextForEditorsOnly() {
        DatasourceHandle handle = catalog.find(utcDatasource).orElseThrow();
        List<Projection.Output> one = new Projection.Detail(List.of(ColumnRef.of("n", DataType.INTEGER))).outputs();
        RenderedSql missing = new RenderedSql("SELECT count(*) FROM sample.no_such_table", List.of());

        assertThatThrownBy(() -> executor.execute(handle, missing, one, 1, Duration.ofSeconds(5), Role.EDITOR, REGIONS))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
                    assertThat(e.getMessage()).contains("no_such_table").doesNotContain(SamplePg.host() + ":");
                    assertThat(e.details()).isEqualTo(new QueryFailedDetails("42P01"));
                });
        assertThatThrownBy(() -> executor.execute(handle, missing, one, 1, Duration.ofSeconds(5), Role.VIEWER, REGIONS))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
                    assertThat(e.getMessage()).isEqualTo("图表取数失败，请联系图表所有者");
                    assertThat(e.details()).isNull();
                });
        // The pooled connection is usable again after the rollback.
        assertThat(regions(1).rowCount()).isEqualTo(1);
    }

    @Test
    void anUnknownDatasourceIsNotFound() {
        QueryIr ir = new QueryIr(Long.MAX_VALUE, REGIONS, new Projection.Detail(List.of(REGION_CODE)), Condition.none(),
                List.of(), 1);

        assertThatThrownBy(() -> queries.run(ir, ctx(QueryEntry.CHART_PREVIEW)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND));
        verify(policy, times(1)).apply(any(), any());
    }

    static JsonNode expected() {
        return JsonMapper.builder().build().readTree(EXPECTED.toFile());
    }
}
