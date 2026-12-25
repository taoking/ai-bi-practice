package org.aibi.query.ir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import org.aibi.common.type.DataType;
import org.aibi.query.QueryService;
import org.aibi.query.request.FilterProblem;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.spec.ChartSpecErrorReason;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** {@link QueryService#checkFilters}: a report's filters by the rules of a chart's (架构 §2.6.7 step 2). */
class ReportFiltersTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PATH = "sources[0].filters[0]";

    private static final long TEXT = 1;
    private static final long UNKNOWN = 7;

    private static final List<DatasetLookup.Field> FIELDS = List.of(
            field(TEXT, DataType.STRING, false), field(2, DataType.DATE, false), field(3, DataType.DATETIME, false),
            field(4, DataType.DECIMAL, false), field(5, DataType.INTEGER, true), field(6, DataType.BOOLEAN, false),
            field(UNKNOWN, DataType.UNKNOWN, false));

    private static DatasetLookup.Field field(long id, DataType type, boolean hidden) {
        return new DatasetLookup.Field(id, "c" + id, (int) id, type, false, "字段" + id, FieldRole.DIMENSION, null,
                hidden);
    }

    private static ReportQuery.Filter filter(int index, long fieldId, FilterOperator operator, String values) {
        List<JsonNode> nodes = new ArrayList<>();
        JSON.readTree(values).forEach(nodes::add);
        return new ReportQuery.Filter(fieldId, operator, nodes, "sources[0].filters[" + index + "]");
    }

    private static List<FilterProblem> check(long fieldId, FilterOperator operator, String values) {
        return QueryService.checkFilters(FIELDS, List.of(filter(0, fieldId, operator, values)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "1 | EQ          | [\"华东\"]",
            "1 | EQ          | [\"\"]",
            "1 | NOT_IN      | [\"华东\", \"华东\"]",
            "1 | CONTAINS    | [\"%_\"]",
            "1 | IS_NULL     | []",
            "2 | BETWEEN     | [\"2026-06-01\", \"2026-06-30\"]",
            "3 | EQ          | [\"2026-06-01\"]",
            "3 | BETWEEN     | [\"2026-06-01T00:00:00\", \"2026-06-30T23:59:59\"]",
            "4 | GT          | [1.5]",
            "4 | IN          | [1, 2.50, 9223372036854775808]",
            "5 | EQ          | [3.0]",
            "6 | EQ          | [false]",
            "6 | IS_NOT_NULL | []"})
    void acceptsWhatAChartAccepts(long fieldId, FilterOperator operator, String values) {
        assertThat(check(fieldId, operator, values)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "99 | EQ      | [1]                                   | .fieldId  | FIELD_NOT_FOUND        | 筛选条件的字段不属于该数据集",
            "7  | IS_NULL | []                                    | .fieldId  | FIELD_TYPE_UNSUPPORTED | 不支持用未知类型的字段筛选",
            "1  | GT      | [\"a\"]                               | .operator | OPERATOR_NOT_ALLOWED   | STRING 类型的字段不能用 GT",
            "2  | IN      | [\"2026-06-01\"]                      | .operator | OPERATOR_NOT_ALLOWED   | DATE 类型的字段不能用 IN",
            "1  | EQ      | []                                    | .values   | VALUE_COUNT            | EQ 需要 1 个值",
            "2  | BETWEEN | [\"2026-06-01\"]                      | .values   | VALUE_COUNT            | BETWEEN 需要 2 个值",
            "1  | IS_NULL | [\"a\"]                               | .values   | VALUE_COUNT            | IS_NULL 不需要值",
            "1  | IN      | []                                    | .values   | VALUE_COUNT            | IN 至少需要 1 个值",
            "1  | EQ      | [1]                                   | .values[0] | VALUE_TYPE_MISMATCH   | 值应为字符串",
            "1  | IN      | [\"a\", null]                         | .values[1] | VALUE_TYPE_MISMATCH   | 值应为字符串",
            "1  | IN      | [\"a\", {\"parameterId\": \"p1\"}]    | .values[1] | VALUE_TYPE_MISMATCH   | 值应为字符串",
            "1  | IN      | [\"a\", \"b\\u0000\"]                 | .values[1] | VALUE_TYPE_MISMATCH   | 包含不允许的字符",
            "2  | BETWEEN | [\"2026-02-01\", \"2026-02-30\"]      | .values[1] | VALUE_TYPE_MISMATCH   | 值应为YYYY-MM-DD 格式的日期",
            "3  | BETWEEN | [\"2026-02-01\", \"2026-02-02T00:00:00\"] | .values | VALUE_TYPE_MISMATCH  | BETWEEN 的两个值必须同为日期或同为日期时间",
            "4  | EQ      | [\"1.5\"]                             | .values[0] | VALUE_TYPE_MISMATCH   | 值应为数字",
            "4  | EQ      | [1e2000]                              | .values[0] | VALUE_TYPE_MISMATCH   | 值应为数字",
            "5  | EQ      | [1.5]                                 | .values[0] | VALUE_TYPE_MISMATCH   | 值应为整数",
            "6  | EQ      | [\"true\"]                            | .values[0] | VALUE_TYPE_MISMATCH   | 值应为布尔值"})
    void reportsTheFirstProblemOfAFilter(long fieldId, FilterOperator operator, String values, String part,
            ChartSpecErrorReason reason, String message) {
        assertThat(check(fieldId, operator, values))
                .containsExactly(new FilterProblem(0, PATH + part, reason, message));
    }

    @Test
    void capsListsAndTextsAtTheChartsLimits() {
        String thousand = IntStream.range(0, 1000).mapToObj(i -> "\"v\"").toList().toString();
        assertThat(check(TEXT, FilterOperator.IN, thousand)).isEmpty();
        assertThat(check(TEXT, FilterOperator.IN, thousand.replace("]", ", \"v\"]"))).containsExactly(
                new FilterProblem(0, PATH + ".values", ChartSpecErrorReason.VALUE_COUNT, "IN 最多 1000 个值"));

        assertThat(check(TEXT, FilterOperator.EQ, "[\"" + "a".repeat(1000) + "\"]")).isEmpty();
        assertThat(check(TEXT, FilterOperator.EQ, "[\"" + "a".repeat(1001) + "\"]")).containsExactly(
                new FilterProblem(0, PATH + ".values[0]", ChartSpecErrorReason.VALUE_TYPE_MISMATCH,
                        "字符串最长 1000 个字符"));
    }

    @Test
    void reportsEveryFilterThatHasAProblem() {
        List<FilterProblem> problems = QueryService.checkFilters(FIELDS, List.of(
                filter(0, TEXT, FilterOperator.EQ, "[1]"),
                filter(1, TEXT, FilterOperator.EQ, "[\"华东\"]"),
                filter(2, 99, FilterOperator.EQ, "[1]")));

        assertThat(problems).extracting(FilterProblem::index, FilterProblem::path, FilterProblem::reason)
                .containsExactly(
                        tuple(0, "sources[0].filters[0].values[0]", ChartSpecErrorReason.VALUE_TYPE_MISMATCH),
                        tuple(2, "sources[0].filters[2].fieldId", ChartSpecErrorReason.FIELD_NOT_FOUND));
    }

    @Test
    void moreThanTwentyFiltersAreAProblemOfTheListAndAllAreStillChecked() {
        List<ReportQuery.Filter> twenty = IntStream.range(0, 20)
                .mapToObj(i -> filter(i, TEXT, FilterOperator.IS_NULL, "[]")).toList();
        assertThat(QueryService.checkFilters(FIELDS, twenty)).isEmpty();

        List<ReportQuery.Filter> more = new ArrayList<>(twenty);
        more.add(filter(20, TEXT, FilterOperator.IS_NULL, "[]"));
        FilterProblem tooMany = new FilterProblem(null, "sources[0].filters", ChartSpecErrorReason.VALUE_COUNT,
                "筛选条件最多 20 个");
        assertThat(QueryService.checkFilters(FIELDS, more)).containsExactly(tooMany);

        // Before and after the twentieth.
        more.set(3, filter(3, TEXT, FilterOperator.EQ, "[1]"));
        more.add(filter(21, 99, FilterOperator.IS_NULL, "[]"));
        more.add(filter(22, TEXT, FilterOperator.IS_NULL, "[]"));
        assertThat(QueryService.checkFilters(FIELDS, more)).containsExactly(tooMany,
                new FilterProblem(3, "sources[0].filters[3].values[0]", ChartSpecErrorReason.VALUE_TYPE_MISMATCH, "值应为字符串"),
                new FilterProblem(21, "sources[0].filters[21].fieldId", ChartSpecErrorReason.FIELD_NOT_FOUND,
                        "筛选条件的字段不属于该数据集"));
    }

    @Test
    void noFiltersIsFine() {
        assertThat(QueryService.checkFilters(FIELDS, List.of())).isEmpty();
    }

    @Test
    void toStringLeavesTheValuesOut() {
        assertThat(filter(0, TEXT, FilterOperator.EQ, "[\"SECRET\"]").toString())
                .isEqualTo("Filter[fieldId=1, operator=EQ, values=1, path=sources[0].filters[0]]");
    }
}
