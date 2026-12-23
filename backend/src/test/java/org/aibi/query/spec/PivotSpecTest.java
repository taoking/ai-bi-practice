package org.aibi.query.spec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.type.DataType;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pivot table specs (openapi.yaml {@code PivotChartSpec}, PRD US-53) through {@link ChartSpecParser} and
 * {@link SpecValidator}. The actual sort order is covered by {@code SpecToIrTest}. The shared samples follow in #439.
 */
class PivotSpecTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_ROWS = 10000;

    /** 101～106 text, 111 date, 121～126 decimal, 131 unknown. */
    private static final DatasetLookup.Dataset DATASET = new DatasetLookup.Dataset(1L, 10L, DatasetKind.TABLE,
            "sample", "orders", null, Stream.of(
                    LongStream.rangeClosed(101, 106).mapToObj(id -> field(id, DataType.STRING)),
                    Stream.of(field(111, DataType.DATE)),
                    LongStream.rangeClosed(121, 126).mapToObj(id -> field(id, DataType.DECIMAL)),
                    Stream.of(field(131, DataType.UNKNOWN))).flatMap(s -> s).toList());

    private static final DatasetLookup LOOKUP = id -> id == 1L ? Optional.of(DATASET) : Optional.empty();

    private static DatasetLookup.Field field(long id, DataType type) {
        String name = "f" + id;
        return new DatasetLookup.Field(id, name, (int) id, type, false, name,
                type.isNumeric() ? FieldRole.MEASURE : FieldRole.DIMENSION,
                type.isNumeric() ? Aggregation.SUM : null, false);
    }

    /** {@code count} dimensions from field {@code first} on. */
    private static String dims(int first, int count) {
        return IntStream.range(first, first + count).mapToObj("{\"fieldId\": %d}"::formatted)
                .collect(Collectors.joining(", ", "[", "]"));
    }

    private static String sums(int count) {
        return IntStream.range(121, 121 + count).mapToObj("{\"fieldId\": %d, \"aggregation\": \"SUM\"}"::formatted)
                .collect(Collectors.joining(", ", "[", "]"));
    }

    private static String pivot(String rows, String columns, String measures, String more) {
        return """
                {"specVersion": 1, "datasetId": 1, "chartType": "PIVOT",
                 "dimensions": %s, "series": %s, "measures": %s%s}
                """.formatted(rows, columns, measures, more.isEmpty() ? "" : ", " + more);
    }

    /** Rows 101, 102, 103, columns 104, 105 and the sum of 121, with {@code sorts}. */
    private static String pivotSortedBy(String sorts) {
        return pivot(dims(101, 3), dims(104, 2), sums(1), "\"sorts\": [" + sorts + "]");
    }

    private static ChartSpec.Pivot valid(String raw) {
        ChartSpec parsed = ChartSpecParser.parse(JSON.readTree(raw));
        return (ChartSpec.Pivot) SpecValidator.validate(parsed, LOOKUP, MAX_ROWS).spec();
    }

    /** As stored: through text, so numbers have the same node types as in a parsed literal. */
    private static JsonNode serialized(ChartSpec spec) {
        return JSON.readTree(JSON.writeValueAsString(spec));
    }

    private static void assertSpecError(String raw, String path, ChartSpecErrorReason reason) {
        assertSpecError(raw, path, reason, null);
    }

    private static void assertSpecError(String raw, String path, ChartSpecErrorReason reason, String message) {
        assertThatThrownBy(() -> valid(raw)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo(ErrorCode.CHART_SPEC_INVALID);
            assertThat(e.details()).isEqualTo(new SpecError(path, reason));
            if (message != null) {
                assertThat(e).hasMessage(message);
            }
        });
    }

    // ---- availability and structure (R2) --------------------------------------------------------

    @Test
    void isRejectedAtChartTypeWhileNotAvailable() {
        JsonNode spec = JSON.readTree(pivot(dims(101, 1), "[]", sums(1), ""));

        assertThatThrownBy(() -> ChartSpecParser.parse(spec, EnumSet.complementOf(EnumSet.of(ChartType.PIVOT))))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.CHART_SPEC_INVALID);
                    assertThat(e.details())
                            .isEqualTo(new SpecError("chartType", ChartSpecErrorReason.INVALID_STRUCTURE));
                });
    }

    @Test
    void parsesEveryPropertyAndSurvivesARoundTrip() {
        String raw = """
                {"specVersion": 1, "datasetId": 1, "chartType": "PIVOT",
                 "dimensions": [{"fieldId": 101}, {"fieldId": 111, "timeGrain": "QUARTER"}],
                 "measures": [{"fieldId": 121, "aggregation": "AVG"}, {"fieldId": 101, "aggregation": "COUNT_DISTINCT"}],
                 "series": [{"fieldId": 102}],
                 "filters": [{"fieldId": 103, "operator": "EQ", "values": ["x"]}],
                 "sorts": [{"fieldId": 102, "direction": "DESC"}],
                 "limit": 500,
                 "options": {"showRowTotals": false, "showColumnTotals": true, "showGrandTotal": false,
                             "showSubtotals": true, "pageSize": 50}}
                """;

        ChartSpec.Pivot spec = valid(raw);

        assertThat(spec).isEqualTo(new ChartSpec.Pivot(1, ChartType.PIVOT, 1L,
                List.of(new ChartSpec.Dimension(101, null), new ChartSpec.Dimension(111, TimeGrain.QUARTER)),
                List.of(new ChartSpec.Measure(121, Aggregation.AVG),
                        new ChartSpec.Measure(101, Aggregation.COUNT_DISTINCT)),
                List.of(new ChartSpec.Dimension(102, null)),
                List.of(new ChartSpec.Filter(103, FilterOperator.EQ, List.of("x"))),
                List.of(new ChartSpec.Sort(102, null, SortDirection.DESC)), 500L,
                new ChartSpec.PivotOptions(false, true, false, true, 50)));
        assertThat(spec.referencedFieldIds()).containsExactly(101L, 111L, 102L, 121L, 103L);
        assertThat(serialized(spec)).isEqualTo(JSON.readTree(raw));
    }

    @Test
    void normalizationFillsOptionalArraysAndDropsUnknownProperties() {
        ChartSpec.Pivot spec = valid("""
                {"specVersion": 1, "datasetId": 1, "chartType": "PIVOT",
                 "dimensions": [{"fieldId": 101}], "measures": [{"fieldId": 121, "aggregation": "SUM"}],
                 "columns": [{"fieldId": 102}], "mode": "DETAIL", "options": {"donut": true}}
                """);

        assertThat(serialized(spec)).isEqualTo(JSON.readTree("""
                {"specVersion": 1, "chartType": "PIVOT", "datasetId": 1,
                 "dimensions": [{"fieldId": 101}], "measures": [{"fieldId": 121, "aggregation": "SUM"}],
                 "series": [], "filters": [], "sorts": [], "options": {}}
                """));
    }

    @ParameterizedTest
    @ValueSource(strings = {"dimensions", "measures"})
    void requiredChannelsMustBePresent(String channel) {
        String raw = pivot(dims(101, 1), "[]", sums(1), "").replace('"' + channel + '"', "\"other\"");

        assertSpecError(raw, channel, ChartSpecErrorReason.INVALID_STRUCTURE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"series", "sorts", "filters"})
    void nullForAnOptionalArrayIsAStructureError(String property) {
        assertSpecError("""
                {"specVersion": 1, "datasetId": 1, "chartType": "PIVOT", "dimensions": [{"fieldId": 101}],
                 "measures": [{"fieldId": 121, "aggregation": "SUM"}], "%s": null}
                """.formatted(property), property, ChartSpecErrorReason.INVALID_STRUCTURE);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "showRowTotals    | null",
            "showColumnTotals | 1",
            "showGrandTotal   | \"true\"",
            "showSubtotals    | \"no\"",
            "pageSize         | 25",
            "pageSize         | null",
            "pageSize         | \"20\""})
    void invalidOptionsAreStructureErrors(String option, String value) {
        assertSpecError(pivot(dims(101, 1), "[]", sums(1), "\"options\": {\"%s\": %s}".formatted(option, value)),
                "options." + option, ChartSpecErrorReason.INVALID_STRUCTURE);
    }

    // ---- channel counts (R5) --------------------------------------------------------------------

    @ParameterizedTest
    @CsvSource({"1, 0, 1", "3, 0, 5", "1, 2, 1", "3, 2, 5"})
    void acceptsChannelCountsUpToTheirLimits(int rows, int columns, int measures) {
        ChartSpec.Pivot spec = valid(pivot(dims(101, rows), dims(104, columns), sums(measures), ""));

        assertThat(spec.dimensions()).hasSize(rows);
        assertThat(spec.series()).hasSize(columns);
        assertThat(spec.measures()).hasSize(measures);
    }

    @ParameterizedTest
    @CsvSource({
            "0, 1, 1, dimensions, 行维度应为 1～3 个",
            "4, 0, 1, dimensions, 行维度应为 1～3 个",
            "1, 0, 0, measures, 度量应为 1～5 个",
            "1, 0, 6, measures, 度量应为 1～5 个",
            "1, 3, 1, series, 列维度应为 0～2 个"})
    void rejectsChannelCountsOutsideTheirLimits(int rows, int columns, int measures, String path, String message) {
        // Columns start at 104, so the 4-row case has no columns to stay free of duplicates.
        assertSpecError(pivot(dims(101, rows), dims(104, columns), sums(measures), ""), path,
                ChartSpecErrorReason.CHANNEL_COUNT, message);
    }

    // ---- sorts (R4, R12) ------------------------------------------------------------------------

    @Test
    void acceptsOneSortKeyPerDimensionInAnyOrder() {
        ChartSpec.Pivot spec = valid(pivotSortedBy("""
                {"fieldId": 105, "direction": "DESC"}, {"fieldId": 103, "direction": "ASC"},
                {"fieldId": 101, "direction": "DESC"}, {"fieldId": 104, "direction": "ASC"},
                {"fieldId": 102, "direction": "DESC"}
                """));

        // Kept as given: the order is only completed when the query is built.
        assertThat(spec.sorts()).extracting(ChartSpec.Sort::fieldId).containsExactly(105L, 103L, 101L, 104L, 102L);
    }

    @Test
    void rejectsMoreThanFiveSortKeysAtSorts() {
        String six = IntStream.of(101, 102, 103, 104, 105, 101)
                .mapToObj("{\"fieldId\": %d, \"direction\": \"ASC\"}"::formatted).collect(Collectors.joining(", "));

        assertSpecError(pivotSortedBy(six), "sorts", ChartSpecErrorReason.SORT_KEY_INVALID, "透视表的排序最多 5 个");
    }

    static Stream<Arguments> invalidSortKeys() {
        String onlyDimensions = "透视表只能按已选的行维度、列维度排序";
        return Stream.of(
                Arguments.of("selected measure", "{\"fieldId\": 121, \"aggregation\": \"SUM\", \"direction\": \"DESC\"}",
                        onlyDimensions),
                Arguments.of("measure field without aggregation", "{\"fieldId\": 121, \"direction\": \"DESC\"}",
                        onlyDimensions),
                Arguments.of("selected dimension with aggregation",
                        "{\"fieldId\": 102, \"aggregation\": \"COUNT\", \"direction\": \"ASC\"}", onlyDimensions),
                Arguments.of("dimension not selected", "{\"fieldId\": 106, \"direction\": \"ASC\"}", onlyDimensions),
                Arguments.of("same dimension twice", "{\"fieldId\": 101, \"direction\": \"DESC\"}",
                        "同一个维度只能设置一次排序"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidSortKeys")
    void rejectsSortKeysThatAreNotDistinctSelectedDimensions(String name, String sort, String message) {
        assertSpecError(pivotSortedBy("{\"fieldId\": 101, \"direction\": \"ASC\"}, " + sort), "sorts[1]",
                ChartSpecErrorReason.SORT_KEY_INVALID, message);
    }

    // ---- fields and duplicates (R4, R6, R7, R13, R14), limit (R11) ------------------------------

    @Test
    void unknownFieldIdsAreReportedInEveryChannel() {
        assertSpecError(pivot("[{\"fieldId\": 101}, {\"fieldId\": 999}]", "[]", sums(1), ""),
                "dimensions[1].fieldId", ChartSpecErrorReason.FIELD_NOT_FOUND);
        assertSpecError(pivot(dims(101, 1), "[{\"fieldId\": 999}]", sums(1), ""),
                "series[0].fieldId", ChartSpecErrorReason.FIELD_NOT_FOUND);
        assertSpecError(pivot(dims(101, 1), "[]", "[{\"fieldId\": 999, \"aggregation\": \"SUM\"}]", ""),
                "measures[0].fieldId", ChartSpecErrorReason.FIELD_NOT_FOUND);
        assertSpecError(pivotSortedBy("{\"fieldId\": 999, \"direction\": \"ASC\"}"),
                "sorts[0].fieldId", ChartSpecErrorReason.FIELD_NOT_FOUND);
    }

    @Test
    void rejectsDuplicatesWithinAndAcrossRowsAndColumns() {
        assertSpecError(pivot("[{\"fieldId\": 101}, {\"fieldId\": 101}]", "[]", sums(1), ""),
                "dimensions[1]", ChartSpecErrorReason.DUPLICATE_FIELD);
        assertSpecError(pivot(dims(101, 2), "[{\"fieldId\": 104}, {\"fieldId\": 102}]", sums(1), ""),
                "series[1]", ChartSpecErrorReason.DUPLICATE_FIELD);
        // Another time grain does not make it another dimension.
        assertSpecError(pivot("[{\"fieldId\": 111, \"timeGrain\": \"YEAR\"}]",
                "[{\"fieldId\": 111, \"timeGrain\": \"MONTH\"}]", sums(1), ""),
                "series[0]", ChartSpecErrorReason.DUPLICATE_FIELD);
        assertSpecError(pivot(dims(101, 1), "[]", """
                [{"fieldId": 121, "aggregation": "SUM"}, {"fieldId": 121, "aggregation": "AVG"},
                 {"fieldId": 121, "aggregation": "SUM"}]
                """, ""), "measures[2]", ChartSpecErrorReason.DUPLICATE_FIELD);
    }

    @Test
    void fieldTypeRulesCoverRowsColumnsAndMeasures() {
        assertSpecError(pivot(dims(101, 1), "[]", "[{\"fieldId\": 102, \"aggregation\": \"SUM\"}]", ""),
                "measures[0].aggregation", ChartSpecErrorReason.AGGREGATION_NOT_ALLOWED);
        assertSpecError(pivot(dims(101, 1), "[{\"fieldId\": 102, \"timeGrain\": \"DAY\"}]", sums(1), ""),
                "series[0].timeGrain", ChartSpecErrorReason.TIME_GRAIN_NOT_ALLOWED);
        assertSpecError(pivot(dims(131, 1), "[]", sums(1), ""),
                "dimensions[0].fieldId", ChartSpecErrorReason.FIELD_TYPE_UNSUPPORTED);
        assertSpecError(pivot(dims(101, 1), dims(131, 1), sums(1), ""),
                "series[0].fieldId", ChartSpecErrorReason.FIELD_TYPE_UNSUPPORTED);
    }

    @Test
    void limitIsCappedByMaxRows() {
        assertThat(valid(pivot(dims(101, 1), "[]", sums(1), "\"limit\": 10000")).limit()).isEqualTo(10000L);
        assertSpecError(pivot(dims(101, 1), "[]", sums(1), "\"limit\": 10001"),
                "limit", ChartSpecErrorReason.LIMIT_EXCEEDED);
    }
}
