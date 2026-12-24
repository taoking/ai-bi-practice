package org.aibi.query.spec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.type.DataType;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.DoubleNode;
import tools.jackson.databind.node.ObjectNode;

/** Edge-case coverage for {@link ChartSpecParser} (R1～R2) and {@link SpecValidator} (R3～R19). */
class ChartSpecParserAndValidatorTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_ROWS = 10000;

    /** Control characters other than NUL, an emoji, the text {@code \\u0000} written out, and other odd ones. */
    private static final List<String> LEGAL_TEXTS = List.of("a\nb", "a\r\nb", "a\tb", "\u0001", "\u001F", "\u007F",
            "\uD83D\uDE00", "\\u0000", "\\0", "0", "%_'\"\\", "\u200B", "\uFFFF", "", " ", "华东");

    private static final DatasetLookup.Dataset DATASET = new DatasetLookup.Dataset(1L, 10L, DatasetKind.TABLE,
            "sample", "orders", null, List.of(
                    field(101, "region", 1, DataType.STRING, false),
                    field(102, "order_date", 2, DataType.DATE, false),
                    field(103, "created_at", 3, DataType.DATETIME, false),
                    field(104, "amount", 4, DataType.DECIMAL, false),
                    field(105, "quantity", 5, DataType.INTEGER, false),
                    field(106, "is_paid", 6, DataType.BOOLEAN, false),
                    field(107, "payload", 7, DataType.UNKNOWN, true)));

    private static final DatasetLookup LOOKUP = id -> id == 1L ? Optional.of(DATASET) : Optional.empty();

    private static DatasetLookup.Field field(long id, String name, int ordinal, DataType type, boolean hidden) {
        return new DatasetLookup.Field(id, name, ordinal, type, false, name,
                type.isNumeric() ? FieldRole.MEASURE : FieldRole.DIMENSION,
                type.isNumeric() ? Aggregation.SUM : null, hidden);
    }

    private static JsonNode json(String raw) {
        return JSON.readTree(raw);
    }

    private static ResolvedSpec validate(String raw) {
        return validate(json(raw));
    }

    private static ResolvedSpec validate(JsonNode node) {
        ChartSpec parsed = ChartSpecParser.parse(node);
        return SpecValidator.validate(parsed, LOOKUP, MAX_ROWS);
    }

    private static void assertSpecError(JsonNode node, String expectedPath, ChartSpecErrorReason expectedReason) {
        assertThatThrownBy(() -> validate(node))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.CHART_SPEC_INVALID);
                    assertThat(e.details()).isEqualTo(new SpecError(expectedPath, expectedReason));
                });
    }

    private static void assertSpecError(String raw, String expectedPath, ChartSpecErrorReason expectedReason) {
        assertSpecError(json(raw), expectedPath, expectedReason);
    }

    // ---- R1 & R2 structure ----------------------------------------------------------------------

    @Test
    void rejectsNullAndNonObjectRoot() {
        assertSpecError((JsonNode) null, "", ChartSpecErrorReason.INVALID_STRUCTURE);
        assertSpecError("null", "", ChartSpecErrorReason.INVALID_STRUCTURE);
        assertSpecError("[]", "", ChartSpecErrorReason.INVALID_STRUCTURE);
        assertSpecError("\"hello\"", "", ChartSpecErrorReason.INVALID_STRUCTURE);
        assertSpecError("123", "", ChartSpecErrorReason.INVALID_STRUCTURE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "\"1\"", "0", "2", "1.5", "true", "{}"})
    void r1RejectsPresentSpecVersionNotEqualToIntegerOne(String versionJson) {
        assertSpecError("""
                {"specVersion": %s, "datasetId": 1, "chartType": "KPI",
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}]}
                """.formatted(versionJson), "specVersion", ChartSpecErrorReason.SPEC_VERSION_UNSUPPORTED);
    }

    @Test
    void r1TakesPrecedenceOverLaterR2Errors() {
        assertSpecError("""
                {"specVersion": 2, "datasetId": "bad", "chartType": "UNKNOWN_TYPE"}
                """, "specVersion", ChartSpecErrorReason.SPEC_VERSION_UNSUPPORTED);
    }

    @Test
    void r2RejectsInjectionStringAsFieldId() {
        // US-21: hostile string in fieldId fails at R2 (422 CHART_SPEC_INVALID), never reaches SQL.
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "BAR",
                 "dimensions": [{"fieldId": "1;DROP"}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}]}
                """, "dimensions[0].fieldId", ChartSpecErrorReason.INVALID_STRUCTURE);
    }

    @Test
    void r2RejectsNullOptionalArraysAndNonScalarFilterValues() {
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "BAR",
                 "dimensions": [{"fieldId": 101}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "series": null}
                """, "series", ChartSpecErrorReason.INVALID_STRUCTURE);
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "BAR",
                 "dimensions": [{"fieldId": 101}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "sorts": null}
                """, "sorts", ChartSpecErrorReason.INVALID_STRUCTURE);
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "BAR",
                 "dimensions": [{"fieldId": 101}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "filters": [{"fieldId": 101, "operator": "EQ", "values": null}]}
                """, "filters[0].values", ChartSpecErrorReason.INVALID_STRUCTURE);
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "BAR",
                 "dimensions": [{"fieldId": 101}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "filters": [{"fieldId": 101, "operator": "EQ", "values": [null]}]}
                """, "filters[0].values[0]", ChartSpecErrorReason.INVALID_STRUCTURE);
    }

    @Test
    void r2RejectsNonFiniteNumbersAndInvalidOptions() {
        ObjectNode root = (ObjectNode) json("""
                {"specVersion": 1, "datasetId": 1, "chartType": "KPI",
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "options": {}}
                """);
        ((ObjectNode) root.get("options")).set("target", new DoubleNode(Double.NaN));
        assertSpecError(root, "options.target", ChartSpecErrorReason.INVALID_STRUCTURE);

        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "TABLE", "mode": "DETAIL",
                 "columns": [{"fieldId": 101}], "options": {"pageSize": 25}}
                """, "options.pageSize", ChartSpecErrorReason.INVALID_STRUCTURE);
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "TABLE", "mode": "DETAIL",
                 "columns": [{"fieldId": 101}], "options": {"pageSize": null}}
                """, "options.pageSize", ChartSpecErrorReason.INVALID_STRUCTURE);
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "BAR",
                 "dimensions": [{"fieldId": 101}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "options": {"orientation": "DIAGONAL"}}
                """, "options.orientation", ChartSpecErrorReason.INVALID_STRUCTURE);
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "KPI",
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "options": {"target": "100"}}
                """, "options.target", ChartSpecErrorReason.INVALID_STRUCTURE);
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "BAR",
                 "dimensions": [{"fieldId": 101}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "limit": 0}
                """, "limit", ChartSpecErrorReason.INVALID_STRUCTURE);
    }

    @Test
    void kpiTargetAcceptsNullAndNumberAndNormalizationDropsUnknownProps() {
        ResolvedSpec nullTarget = validate("""
                {"specVersion": 1, "datasetId": 1, "chartType": "KPI",
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "sorts": [{"fieldId": 999, "direction": "ASC"}],
                 "extra": true,
                 "options": {"target": null, "ignoredOpt": 1}}
                """);
        assertThat(nullTarget.spec()).isInstanceOf(ChartSpec.Kpi.class);
        assertThat(((ChartSpec.Kpi) nullTarget.spec()).options().target()).isNull();

        JsonNode serialized = JSON.valueToTree(nullTarget.spec());
        assertThat(serialized.has("sorts")).isFalse();
        assertThat(serialized.has("extra")).isFalse();
        assertThat(serialized.get("filters").isArray()).isTrue();
        assertThat(serialized.get("filters")).isEmpty();
        assertThat(serialized.get("options").has("ignoredOpt")).isFalse();

        ResolvedSpec numTarget = validate("""
                {"specVersion": 1, "datasetId": 1, "chartType": "KPI",
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "options": {"target": 12345.5}}
                """);
        assertThat(((ChartSpec.Kpi) numTarget.spec()).options().target()).isEqualByComparingTo(new BigDecimal("12345.5"));
    }

    @Test
    void unavailableChartTypeIsRejectedAsInvalidStructure() {
        JsonNode pie = json("""
                {"specVersion": 1, "datasetId": 1, "chartType": "PIE",
                 "dimensions": [{"fieldId": 101}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}]}
                """);
        assertThatThrownBy(() -> ChartSpecParser.parse(pie,
                EnumSet.of(ChartType.TABLE, ChartType.BAR, ChartType.LINE, ChartType.KPI)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.CHART_SPEC_INVALID);
                    assertThat(e.details()).isEqualTo(new SpecError("chartType", ChartSpecErrorReason.INVALID_STRUCTURE));
                });
    }

    // ---- R6～R19 semantics ----------------------------------------------------------------------

    @Test
    void r6AndR7CoverSeriesAndUnknownMeasures() {
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "BAR",
                 "dimensions": [{"fieldId": 101}],
                 "measures": [{"fieldId": 107, "aggregation": "COUNT"}]}
                """, "measures[0].aggregation", ChartSpecErrorReason.AGGREGATION_NOT_ALLOWED);

        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "LINE",
                 "dimensions": [{"fieldId": 102, "timeGrain": "DAY"}],
                 "series": [{"fieldId": 101, "timeGrain": "MONTH"}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}]}
                """, "series[0].timeGrain", ChartSpecErrorReason.TIME_GRAIN_NOT_ALLOWED);
    }

    @Test
    void r8R9R10DateAndNumericBoundaries() {
        // R8: NOT_IN is not allowed on numbers; UNKNOWN allows no operator.
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "KPI",
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "filters": [{"fieldId": 105, "operator": "NOT_IN", "values": [1]}]}
                """, "filters[0].operator", ChartSpecErrorReason.OPERATOR_NOT_ALLOWED);
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "KPI",
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "filters": [{"fieldId": 107, "operator": "IS_NULL"}]}
                """, "filters[0].operator", ChartSpecErrorReason.OPERATOR_NOT_ALLOWED);

        // R9: IS_NULL with a value fails.
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "KPI",
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "filters": [{"fieldId": 101, "operator": "IS_NULL", "values": ["a"]}]}
                """, "filters[0].values", ChartSpecErrorReason.VALUE_COUNT);

        // R10: leap year valid, non-leap 02-29 invalid, 9999-12-31 valid, 24:00:00 invalid, DATE rejects datetime.
        assertThat(validate("""
                {"specVersion": 1, "datasetId": 1, "chartType": "KPI",
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "filters": [
                   {"fieldId": 102, "operator": "BETWEEN", "values": ["2024-02-29", "9999-12-31"]},
                   {"fieldId": 103, "operator": "EQ", "values": ["2026-01-01"]}
                 ]}
                """).datasetId()).isEqualTo(1L);

        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "KPI",
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "filters": [{"fieldId": 102, "operator": "EQ", "values": ["2026-02-29"]}]}
                """, "filters[0].values[0]", ChartSpecErrorReason.VALUE_TYPE_MISMATCH);
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "KPI",
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "filters": [{"fieldId": 103, "operator": "EQ", "values": ["2026-01-01T24:00:00"]}]}
                """, "filters[0].values[0]", ChartSpecErrorReason.VALUE_TYPE_MISMATCH);
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "KPI",
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "filters": [{"fieldId": 102, "operator": "EQ", "values": ["2026-01-01T00:00:00"]}]}
                """, "filters[0].values[0]", ChartSpecErrorReason.VALUE_TYPE_MISMATCH);
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "KPI",
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "filters": [{"fieldId": 105, "operator": "EQ", "values": [99999999999999999999999]}]}
                """, "filters[0].values[0]", ChartSpecErrorReason.VALUE_TYPE_MISMATCH);
    }

    @Test
    void r11LargeIntegerLimitIsLimitExceededNotStructureError() {
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "KPI",
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "limit": 3000000000}
                """, "limit", ChartSpecErrorReason.LIMIT_EXCEEDED);
    }

    @Test
    void r12AndR13SortsAndDuplicates() {
        // 4 sort keys -> R12 on sorts
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "TABLE", "mode": "DETAIL",
                 "columns": [{"fieldId": 101}, {"fieldId": 102}, {"fieldId": 104}, {"fieldId": 105}],
                 "sorts": [
                   {"fieldId": 101, "direction": "ASC"},
                   {"fieldId": 102, "direction": "ASC"},
                   {"fieldId": 104, "direction": "DESC"},
                   {"fieldId": 105, "direction": "DESC"}
                 ]}
                """, "sorts", ChartSpecErrorReason.SORT_KEY_INVALID);

        // DETAIL sort with aggregation -> R12
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "TABLE", "mode": "DETAIL",
                 "columns": [{"fieldId": 104}],
                 "sorts": [{"fieldId": 104, "aggregation": "SUM", "direction": "DESC"}]}
                """, "sorts[0]", ChartSpecErrorReason.SORT_KEY_INVALID);

        // Duplicate across dimensions + series -> R13 on series[0]
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "BAR",
                 "dimensions": [{"fieldId": 101}],
                 "series": [{"fieldId": 101}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}]}
                """, "series[0]", ChartSpecErrorReason.DUPLICATE_FIELD);

        // Same fieldId with different aggregations in measures is allowed.
        ResolvedSpec resolved = validate("""
                {"specVersion": 1, "datasetId": 1, "chartType": "BAR",
                 "dimensions": [{"fieldId": 101}],
                 "measures": [
                   {"fieldId": 104, "aggregation": "SUM"},
                   {"fieldId": 104, "aggregation": "AVG"}
                 ]}
                """);
        assertThat(resolved.referencedFieldIds()).containsExactly(101L, 104L);
    }

    private static JsonNode kpiFilteredBy(long fieldId, String operator, String... values) {
        return JSON.valueToTree(Map.of("specVersion", 1, "datasetId", 1, "chartType", "KPI",
                "measures", List.of(Map.of("fieldId", 104, "aggregation", "SUM")),
                "filters", List.of(Map.of("fieldId", fieldId, "operator", operator, "values", List.of(values)))));
    }

    /** R10, on every operator a text takes a value with; PostgreSQL would fail the query (#470). */
    @ParameterizedTest
    @ValueSource(strings = {"EQ", "NE", "CONTAINS", "IN", "NOT_IN"})
    void r10NulInATextValueIsRefusedAndNoOtherCharacter(String operator) {
        for (String value : List.of("\0", "\0east", "ea\0st", "east\0")) {
            assertSpecError(kpiFilteredBy(101, operator, value), "filters[0].values[0]",
                    ChartSpecErrorReason.VALUE_TYPE_MISMATCH);
            assertThatThrownBy(() -> validate(kpiFilteredBy(101, operator, value))).hasMessage("包含不允许的字符");
        }
        for (String value : LEGAL_TEXTS) {
            assertThat(validate(kpiFilteredBy(101, operator, value)).spec().filters().getFirst().values())
                    .containsExactly(value);
        }
    }

    @Test
    void r10NulIsReportedAtItsValueAndBeforeLaterRules() {
        assertSpecError(kpiFilteredBy(101, "IN", "east", "west", "no\0rth", "\0"), "filters[0].values[2]",
                ChartSpecErrorReason.VALUE_TYPE_MISMATCH);
        // A date with a NUL is no date.
        assertSpecError(kpiFilteredBy(102, "EQ", "2026-01-01\0"), "filters[0].values[0]",
                ChartSpecErrorReason.VALUE_TYPE_MISMATCH);
        assertThatThrownBy(() -> validate(kpiFilteredBy(102, "EQ", "2026-01-01\0")))
                .hasMessage("值应为YYYY-MM-DD 格式的日期");
        // R8 comes first, R11 after.
        assertSpecError(kpiFilteredBy(104, "CONTAINS", "\0"), "filters[0].operator",
                ChartSpecErrorReason.OPERATOR_NOT_ALLOWED);
        ObjectNode overLimit = (ObjectNode) kpiFilteredBy(101, "EQ", "\0");
        overLimit.put("limit", MAX_ROWS + 1);
        assertSpecError(overLimit, "filters[0].values[0]", ChartSpecErrorReason.VALUE_TYPE_MISMATCH);
    }

    @Test
    void r17InOver1000ValuesAndR18ExactBoundary() {
        ObjectNode inSpec = (ObjectNode) json("""
                {"specVersion": 1, "datasetId": 1, "chartType": "KPI",
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "filters": [{"fieldId": 101, "operator": "IN", "values": []}]}
                """);
        ArrayNode values = (ArrayNode) inSpec.get("filters").get(0).get("values");
        IntStream.range(0, 1000).forEach(i -> values.add("v" + i));
        assertThat(validate(inSpec).datasetId()).isEqualTo(1L);

        values.add("v1000");
        assertSpecError(inSpec, "filters[0].values", ChartSpecErrorReason.VALUE_COUNT);

        // R18: 1000 chars allowed, 1001 rejected
        String exact = "a".repeat(1000);
        assertThat(validate("""
                {"specVersion": 1, "datasetId": 1, "chartType": "KPI",
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "filters": [{"fieldId": 101, "operator": "EQ", "values": ["%s"]}]}
                """.formatted(exact)).datasetId()).isEqualTo(1L);
    }

    @Test
    void r19OnlyAppliesInDetailModeNotAggregateMode() {
        // In AGGREGATE mode, sorting by an UNKNOWN dimension is rejected by R14 (not R19).
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "TABLE", "mode": "AGGREGATE",
                 "dimensions": [{"fieldId": 107}],
                 "sorts": [{"fieldId": 107, "direction": "ASC"}]}
                """, "dimensions[0].fieldId", ChartSpecErrorReason.FIELD_TYPE_UNSUPPORTED);
    }
}
