package org.aibi.query.result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.StringWriter;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;

import org.aibi.common.type.DataType;
import org.junit.jupiter.api.Test;

/**
 * The JSON of {@link QueryResult} (openapi.yaml {@code QueryResult}, PRD US-24, 数据模型 §4.3, ADR-007 rule 4).
 * The cell form must not depend on the mapper's settings, so it is checked with a default mapper and with one whose
 * date setting is the opposite ({@code WRITE_DATES_AS_TIMESTAMPS}; the number settings are left at their defaults).
 */
class QueryResultJsonTest {

    static final JsonMapper DEFAULT = JsonMapper.builder().build();
    static final JsonMapper OTHER = JsonMapper.builder().enable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS).build();

    static QueryResult result(Object... cells) {
        List<ResultColumn> columns = new ArrayList<>();
        for (int i = 0; i < cells.length; i++) {
            columns.add(new ResultColumn("c" + i, ColumnKind.COLUMN, null, "c" + i, DataType.STRING, null, null));
        }
        return new QueryResult(columns, List.of(Arrays.asList(cells)), false, 1);
    }

    /** The {@code rows} text as written (not re-parsed, which would turn {@code 7.50} into a double). */
    static String rows(JsonMapper mapper, QueryResult result) {
        String json = mapper.writeValueAsString(result);
        int start = json.indexOf("\"rows\":") + "\"rows\":".length();
        return json.substring(start, json.indexOf(",\"rowCount\":", start));
    }

    @Test
    void cellsHaveTheirUs24Form() {
        QueryResult result = result("华东", 42L, new BigDecimal("7802233.50"), true, LocalDate.of(2025, 12, 31),
                LocalDateTime.of(2026, 1, 1, 0, 0), LocalDateTime.of(2025, 12, 31, 23, 59, 59, 999_000_000), null);

        for (JsonMapper mapper : List.of(DEFAULT, OTHER)) {
            assertThat(rows(mapper, result)).isEqualTo(
                    "[[\"华东\",42,7802233.50,true,\"2025-12-31\",\"2026-01-01T00:00:00\",\"2025-12-31T23:59:59\",null]]");
        }
    }

    /** The same form for values that are not in rows, such as the cells of a report. */
    @Test
    void aSingleValueIsWrittenAsInRows() {
        List<Object> values = Arrays.asList("华东", 42L, new BigInteger("18446744073709551615"), new BigDecimal("1.50E-7"),
                false, LocalDate.of(1, 1, 1), LocalDateTime.of(2026, 1, 1, 0, 0), null);
        for (Object value : values) {
            StringWriter written = new StringWriter();
            try (JsonGenerator gen = DEFAULT.createGenerator(written)) {
                RowsSerializer.writeCell(value, gen);
            }
            assertThat("[[" + written + "]]").isEqualTo(rows(DEFAULT, result(value)));
        }
    }

    /** ADR-007 rule 4: {@code BigDecimal.toString()} would give {@code 1.234...E-7}. */
    @Test
    void tinyDecimalsAreWrittenPlainWithTheirTrailingZeros() {
        BigDecimal mysqlAvg = new BigDecimal("0.000000123400000000000000000000");
        BigDecimal pgAvg = new BigDecimal("0.00000012340000000000");
        BigDecimal large = new BigDecimal("1E+3");
        assertThat(mysqlAvg.toString()).contains("E-7");
        assertThat(large.toString()).isEqualTo("1E+3");

        for (JsonMapper mapper : List.of(DEFAULT, OTHER)) {
            String json = mapper.writeValueAsString(result(mysqlAvg, pgAvg, large, new BigDecimal("0.00")));

            assertThat(json).contains("\"rows\":[[0.000000123400000000000000000000,0.00000012340000000000,1000,0.00]]")
                    .doesNotContain("E-", "E+");
            JsonNode cell = mapper.readTree(json).get("rows").get(0).get(0);
            assertThat(cell.isNumber()).isTrue();
        }
    }

    @Test
    void integersBeyondLongAreJsonIntegers() {
        BigInteger unsignedMax = new BigInteger("18446744073709551615");

        assertThat(rows(DEFAULT, result(unsignedMax, Long.MIN_VALUE)))
                .isEqualTo("[[18446744073709551615,-9223372036854775808]]");
    }

    @Test
    void rowCountTruncatedAndLimitAreWritten() {
        QueryResult result = new QueryResult(
                List.of(new ResultColumn("d0", ColumnKind.DIMENSION, 5L, "区域", DataType.STRING, null, null),
                        new ResultColumn("m0", ColumnKind.MEASURE, 6L, "金额", DataType.DECIMAL, Aggregation.SUM, null)),
                List.of(List.of("华东", new BigDecimal("1.50")), List.of("华北", new BigDecimal("2.00"))), true, 2);

        JsonNode tree = DEFAULT.readTree(DEFAULT.writeValueAsString(result));

        assertThat(tree.propertyNames()).containsExactly("columns", "rows", "rowCount", "truncated", "limit");
        assertThat(tree.get("rowCount").isInt()).isTrue();
        assertThat(tree.get("rowCount").asInt()).isEqualTo(2);
        assertThat(tree.get("truncated").asBoolean()).isTrue();
        assertThat(tree.get("limit").asInt()).isEqualTo(2);
        assertThat(tree.get("columns").get(1).get("aggregation").asString()).isEqualTo("SUM");
    }

    @Test
    void anEmptyResultHasRowCountZero() {
        QueryResult empty = new QueryResult(List.of(), List.of(), false, 0);

        assertThat(DEFAULT.writeValueAsString(empty))
                .isEqualTo("{\"columns\":[],\"rows\":[],\"rowCount\":0,\"truncated\":false,\"limit\":0}");
    }

    /** openapi.yaml: {@code ignored*} appear only in dashboard chart data responses, {@code totals} only for pivots. */
    @Test
    void ignoredFilterIdsAreWrittenOnlyWhenSet() {
        QueryResult plain = new QueryResult(List.of(), List.of(), false, 0);
        QueryResult none = new QueryResult(List.of(), List.of(), false, 0, null, List.of(), List.of());
        QueryResult some = new QueryResult(List.of(), List.of(), false, 0, null,
                List.of("f-region", "f_2"), List.of(3L));

        assertThat(plain.ignoredFilterIds()).isNull();
        assertThat(DEFAULT.readTree(DEFAULT.writeValueAsString(plain)).has("ignoredFilterIds")).isFalse();
        assertThat(DEFAULT.writeValueAsString(none)).isEqualTo(
                "{\"columns\":[],\"rows\":[],\"rowCount\":0,\"truncated\":false,\"limit\":0,\"ignoredFilterIds\":[],"
                        + "\"ignoredCrossFilterChartIds\":[]}");
        JsonNode tree = DEFAULT.readTree(DEFAULT.writeValueAsString(some));
        assertThat(tree.propertyNames()).containsExactly("columns", "rows", "rowCount", "truncated", "limit",
                "ignoredFilterIds", "ignoredCrossFilterChartIds");
        assertThat(tree.get("ignoredCrossFilterChartIds").get(0).asLong()).isEqualTo(3L);
        assertThat(tree.get("ignoredFilterIds").get(0).asString()).isEqualTo("f-region");
        assertThat(tree.get("ignoredFilterIds").get(1).asString()).isEqualTo("f_2");
    }

    @Test
    void totalsHaveTheContractFieldsTheCellFormOfRowsAndSurviveWithIgnored() {
        QueryResult pivot = new QueryResult(List.of(), List.of(), true, 2, List.of(new PivotTotals(1, true, false,
                List.of(Arrays.asList("华东", null, LocalDate.of(2026, 1, 1), new BigDecimal("1.234E-7"))))), null, null);

        JsonNode tree = DEFAULT.readTree(DEFAULT.writeValueAsString(pivot));
        assertThat(tree.propertyNames()).containsExactly("columns", "rows", "rowCount", "truncated", "limit", "totals");
        assertThat(OTHER.writeValueAsString(pivot.totals())).isEqualTo("[{\"rowDimensionCount\":1,\"bySeries\":true,"
                + "\"truncated\":false,\"rows\":[[\"华东\",null,\"2026-01-01\",0.0000001234]]}]");
        assertThat(pivot.withIgnored(List.of("f1"), List.of(3L)))
                .isEqualTo(new QueryResult(List.of(), List.of(), true, 2, pivot.totals(), List.of("f1"), List.of(3L)));
    }

    @Test
    void ignoredFilterIdsAreCopied() {
        List<String> ids = new ArrayList<>(List.of("f1"));
        QueryResult result = new QueryResult(List.of(), List.of(), false, 0, null, ids, null);
        ids.add("f2");

        assertThat(result.ignoredFilterIds()).containsExactly("f1");
        assertThatThrownBy(() -> result.ignoredFilterIds().add("f3")).isInstanceOf(UnsupportedOperationException.class);
    }

    /** The result mapper never produces these (架构 §2.8.2); if it did, the response fails instead of guessing. */
    @Test
    void otherCellTypesAreABug() {
        for (Object bad : new Object[] {Timestamp.valueOf("2026-01-01 00:00:00"), 1.5d, 7, new Object()}) {
            assertThatThrownBy(() -> DEFAULT.writeValueAsString(result(bad))).as("%s", bad.getClass())
                    .hasRootCauseInstanceOf(IllegalStateException.class);
        }
    }

    /** openapi.yaml {@code FieldValues} + {@code ScalarValue} (PRD US-35, US-24). */
    @Test
    void fieldValuesWritesUs24ScalarsAndRejectsNulls() {
        FieldValues fv = new FieldValues(List.of("华东", 42L, new BigInteger("18446744073709551615"),
                new BigDecimal("0.0000001234"), true, LocalDate.of(2025, 12, 31),
                LocalDateTime.of(2026, 1, 1, 8, 5, 0, 500_000_000)), true);

        for (JsonMapper mapper : List.of(DEFAULT, OTHER)) {
            assertThat(mapper.writeValueAsString(fv)).isEqualTo(
                    "{\"values\":[\"华东\",42,18446744073709551615,0.0000001234,true,\"2025-12-31\",\"2026-01-01T08:05:00\"],\"truncated\":true}");
        }
        assertThat(DEFAULT.writeValueAsString(new FieldValues(List.of(), false)))
                .isEqualTo("{\"values\":[],\"truncated\":false}");
        assertThatThrownBy(() -> new FieldValues(Arrays.asList("a", null), false))
                .isInstanceOf(NullPointerException.class);
    }
}
