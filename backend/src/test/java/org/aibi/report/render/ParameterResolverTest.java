package org.aibi.report.render;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.DateOffset;
import org.aibi.report.template.ReportTemplate.DateOffsetUnit;
import org.aibi.report.template.ReportTemplate.Filter;
import org.aibi.report.template.ReportTemplate.FixedDefault;
import org.aibi.report.template.ReportTemplate.LiteralPart;
import org.aibi.report.template.ReportTemplate.OptionSource;
import org.aibi.report.template.ReportTemplate.Parameter;
import org.aibi.report.template.ReportTemplate.ParameterPart;
import org.aibi.report.template.ReportTemplate.ParameterType;
import org.aibi.report.template.ReportTemplate.ParameterValueType;
import org.aibi.report.template.ReportTemplate.Parent;
import org.aibi.report.template.ReportTemplate.RelativeDefault;
import org.aibi.report.template.ReportTemplate.RelativePreset;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTemplate.Text;
import org.aibi.report.template.Templates;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.NullNode;

/** Unit tests for {@link ParameterResolver}: defaults, relative dates, validation, offsets and text interpolation. */
class ParameterResolverTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Templates.fixtureDatasets();
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-06-15T08:00:00Z"), ZoneOffset.UTC);

    @Test
    void rejectsUnknownParameterIds() {
        ReportTemplate tpl = new ReportTemplate(1, 1, 1, List.of(), List.of(), List.of());

        ValidationFailedException ex = catchThrowableOfType(ValidationFailedException.class,
                () -> ParameterResolver.resolve(tpl, DATASETS, params("{\"ghost\":\"x\"}"), FIXED_CLOCK));

        assertThat(ex.fieldErrors()).extracting(FieldErrorItem::field, FieldErrorItem::code)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("parameters.ghost", "NOT_FOUND"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            TODAY        | 2026-06-15 | 2026-06-15
            YESTERDAY    | 2026-06-14 | 2026-06-14
            THIS_MONTH   | 2026-06-01 | 2026-06-30
            LAST_MONTH   | 2026-05-01 | 2026-05-31
            THIS_YEAR    | 2026-01-01 | 2026-12-31
            LAST_YEAR    | 2025-01-01 | 2025-12-31
            LAST_7_DAYS  | 2026-06-09 | 2026-06-15
            LAST_30_DAYS | 2026-05-17 | 2026-06-15
            """)
    void resolvesAllRelativeDateRangePresetsInUtc(RelativePreset preset, String expectedStart, String expectedEnd) {
        Parameter p = new Parameter("p-range", "日期", ParameterType.DATE_RANGE, null, true, null,
                new RelativeDefault(preset));
        ReportTemplate tpl = templateWith(List.of(p),
                List.of(new Filter(102, FilterOperator.BETWEEN, List.of(), "p-range", null)),
                List.of(textPartsCell("c1", new ParameterPart("p-range"))));

        ParameterResolver.Resolved resolved = ParameterResolver.resolve(tpl, DATASETS, null, FIXED_CLOCK);

        ReportQuery.Filter filter = resolved.sourceFilters().get("s1").getFirst();
        assertThat(filter.operator()).isEqualTo(FilterOperator.BETWEEN);
        assertThat(filter.values()).extracting(JsonNode::asString).containsExactly(expectedStart, expectedEnd);
        assertThat(resolved.textValues().get("c1")).isEqualTo(expectedStart + " ~ " + expectedEnd);
    }

    @Test
    void resolvesRelativeMonthPresetsAndAppliesMonthAndYearOffsets() {
        Parameter pThis = new Parameter("p-this", "本月", ParameterType.MONTH, null, true, null,
                new RelativeDefault(RelativePreset.THIS_MONTH));
        Parameter pLast = new Parameter("p-last", "上月", ParameterType.MONTH, null, true, null,
                new RelativeDefault(RelativePreset.LAST_MONTH));
        ReportTemplate tpl = templateWith(List.of(pThis, pLast), List.of(
                new Filter(102, FilterOperator.BETWEEN, List.of(), "p-this", new DateOffset(DateOffsetUnit.MONTH, -4)),
                new Filter(102, FilterOperator.GTE, List.of(), "p-last", new DateOffset(DateOffsetUnit.YEAR, -1)),
                new Filter(102, FilterOperator.LTE, List.of(), "p-last", null),
                new Filter(102, FilterOperator.GT, List.of(), "p-this", null),
                new Filter(102, FilterOperator.LT, List.of(), "p-this", null)),
                List.of(textPartsCell("c1", new ParameterPart("p-this"), new LiteralPart("/"),
                        new ParameterPart("p-last"))));

        ParameterResolver.Resolved resolved = ParameterResolver.resolve(tpl, DATASETS, null, FIXED_CLOCK);

        List<ReportQuery.Filter> filters = resolved.sourceFilters().get("s1");
        // 2026-06 minus 4 months = 2026-02 (28 days)
        assertThat(filters.get(0).operator()).isEqualTo(FilterOperator.BETWEEN);
        assertThat(filters.get(0).values()).extracting(JsonNode::asString).containsExactly("2026-02-01", "2026-02-28");
        // 2026-05 minus 1 year = 2025-05, GTE -> first day
        assertThat(filters.get(1).operator()).isEqualTo(FilterOperator.GTE);
        assertThat(filters.get(1).values()).extracting(JsonNode::asString).containsExactly("2025-05-01");
        // 2026-05 LTE -> last day
        assertThat(filters.get(2).operator()).isEqualTo(FilterOperator.LTE);
        assertThat(filters.get(2).values()).extracting(JsonNode::asString).containsExactly("2026-05-31");
        // 2026-06 GT -> last day, LT -> first day
        assertThat(filters.get(3).operator()).isEqualTo(FilterOperator.GT);
        assertThat(filters.get(3).values()).extracting(JsonNode::asString).containsExactly("2026-06-30");
        assertThat(filters.get(4).operator()).isEqualTo(FilterOperator.LT);
        assertThat(filters.get(4).values()).extracting(JsonNode::asString).containsExactly("2026-06-01");
        assertThat(resolved.textValues().get("c1")).isEqualTo("2026-06/2026-05");
    }

    @Test
    void dateRangeClampsMonthEndOnOffsetAndExpandsOpenEndedBounds() {
        Parameter p = new Parameter("p-range", "范围", ParameterType.DATE_RANGE, null, false, null, null);
        ReportTemplate tpl = templateWith(List.of(p),
                List.of(new Filter(102, FilterOperator.BETWEEN, List.of(), "p-range",
                        new DateOffset(DateOffsetUnit.MONTH, -1))),
                List.of(textPartsCell("c1", new ParameterPart("p-range"))));

        // Month-end clamping: 2026-03-31 minus 1 month -> 2026-02-28
        ParameterResolver.Resolved both = ParameterResolver.resolve(tpl, DATASETS,
                params("{\"p-range\":[\"2026-03-01\",\"2026-03-31\"]}"), FIXED_CLOCK);
        assertThat(both.sourceFilters().get("s1").getFirst().operator()).isEqualTo(FilterOperator.BETWEEN);
        assertThat(both.sourceFilters().get("s1").getFirst().values()).extracting(JsonNode::asString)
                .containsExactly("2026-02-01", "2026-02-28");
        assertThat(both.textValues().get("c1")).isEqualTo("2026-03-01 ~ 2026-03-31");

        // Open-ended start only -> GTE, text "start 起"
        ParameterResolver.Resolved startOnly = ParameterResolver.resolve(tpl, DATASETS,
                params("{\"p-range\":[\"2026-03-31\",null]}"), FIXED_CLOCK);
        assertThat(startOnly.sourceFilters().get("s1").getFirst().operator()).isEqualTo(FilterOperator.GTE);
        assertThat(startOnly.sourceFilters().get("s1").getFirst().values()).extracting(JsonNode::asString)
                .containsExactly("2026-02-28");
        assertThat(startOnly.textValues().get("c1")).isEqualTo("2026-03-31 起");

        // Open-ended end only -> LTE, text "至 end"
        ParameterResolver.Resolved endOnly = ParameterResolver.resolve(tpl, DATASETS,
                params("{\"p-range\":[null,\"2026-03-31\"]}"), FIXED_CLOCK);
        assertThat(endOnly.sourceFilters().get("s1").getFirst().operator()).isEqualTo(FilterOperator.LTE);
        assertThat(endOnly.sourceFilters().get("s1").getFirst().values()).extracting(JsonNode::asString)
                .containsExactly("2026-02-28");
        assertThat(endOnly.textValues().get("c1")).isEqualTo("至 2026-03-31");
    }

    @Test
    void explicitNullEmptyArrayOrBothNullRangeClearsParameterWithoutApplyingDefault() {
        Parameter pOpt = new Parameter("p-opt", "区域", ParameterType.SINGLE_SELECT, ParameterValueType.STRING, false,
                null, new FixedDefault("华东"));
        Parameter pMulti = new Parameter("p-multi", "多选", ParameterType.MULTI_SELECT, ParameterValueType.STRING, false,
                null, new FixedDefault(List.of("华东", "华北")));
        Parameter pRange = new Parameter("p-range", "范围", ParameterType.DATE_RANGE, null, false, null,
                new RelativeDefault(RelativePreset.THIS_MONTH));
        ReportTemplate tpl = templateWith(List.of(pOpt, pMulti, pRange), List.of(
                new Filter(104, FilterOperator.EQ, List.of(), "p-opt", null),
                new Filter(104, FilterOperator.IN, List.of(), "p-multi", null),
                new Filter(102, FilterOperator.BETWEEN, List.of(), "p-range", null)),
                List.of(textPartsCell("c1", new ParameterPart("p-opt"), new LiteralPart("|"),
                        new ParameterPart("p-multi"), new LiteralPart("|"), new ParameterPart("p-range"))));

        // Explicit clear skips all 3 optional filters and formats empty values as "".
        Map<String, JsonNode> cleared = new LinkedHashMap<>();
        cleared.put("p-opt", NullNode.getInstance());
        cleared.put("p-multi", JSON.readTree("[]"));
        cleared.put("p-range", JSON.readTree("[null,null]"));

        ParameterResolver.Resolved resolved = ParameterResolver.resolve(tpl, DATASETS, cleared, FIXED_CLOCK);

        assertThat(resolved.sourceFilters().get("s1")).isEmpty();
        assertThat(resolved.textValues().get("c1")).isEqualTo("||");

        // Same explicit clear on a required parameter fails with REQUIRED even when defaultValue exists.
        Parameter pReq = new Parameter("p-req", "必填月", ParameterType.MONTH, null, true, null,
                new FixedDefault("2026-06"));
        ReportTemplate reqTpl = templateWith(List.of(pReq), List.of(), List.of());
        ValidationFailedException ex = catchThrowableOfType(ValidationFailedException.class,
                () -> ParameterResolver.resolve(reqTpl, DATASETS, params("{\"p-req\":null}"), FIXED_CLOCK));
        assertThat(ex.fieldErrors()).extracting(FieldErrorItem::field, FieldErrorItem::code)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("parameters.p-req", FieldErrorItem.REQUIRED));
    }

    @Test
    void validatesTypesFormatsSizesAndDateOffsetYearBounds() {
        Parameter pStr = new Parameter("p-str", "文本", ParameterType.SINGLE_SELECT, ParameterValueType.STRING, false,
                null, null);
        Parameter pInt = new Parameter("p-int", "整数", ParameterType.SINGLE_SELECT, ParameterValueType.INTEGER, false,
                null, null);
        Parameter pBool = new Parameter("p-bool", "布尔", ParameterType.SINGLE_SELECT, ParameterValueType.BOOLEAN, false,
                null, null);
        Parameter pMulti = new Parameter("p-multi", "多选", ParameterType.MULTI_SELECT, ParameterValueType.INTEGER, false,
                null, null);
        Parameter pRange = new Parameter("p-range", "范围", ParameterType.DATE_RANGE, null, false, null, null);
        Parameter pMonth = new Parameter("p-month", "月份", ParameterType.MONTH, null, false, null, null);
        ReportTemplate tpl = templateWith(List.of(pStr, pInt, pBool, pMulti, pRange, pMonth), List.of(
                new Filter(102, FilterOperator.BETWEEN, List.of(), "p-month", new DateOffset(DateOffsetUnit.YEAR, 1))),
                List.of());

        // Type & pattern errors
        ValidationFailedException bad1 = catchThrowableOfType(ValidationFailedException.class,
                () -> ParameterResolver.resolve(tpl, DATASETS, params("""
                        {"p-str": 123, "p-int": 1.5, "p-bool": "true", "p-multi": "x",
                         "p-range": ["2026-02-30", "2026-03-01"], "p-month": "2026-13"}"""), FIXED_CLOCK));
        assertThat(bad1.fieldErrors()).extracting(FieldErrorItem::field, FieldErrorItem::code).containsExactly(
                org.assertj.core.groups.Tuple.tuple("parameters.p-str", FieldErrorItem.TYPE_MISMATCH),
                org.assertj.core.groups.Tuple.tuple("parameters.p-int", FieldErrorItem.TYPE_MISMATCH),
                org.assertj.core.groups.Tuple.tuple("parameters.p-bool", FieldErrorItem.TYPE_MISMATCH),
                org.assertj.core.groups.Tuple.tuple("parameters.p-multi", FieldErrorItem.TYPE_MISMATCH),
                org.assertj.core.groups.Tuple.tuple("parameters.p-range", FieldErrorItem.PATTERN),
                org.assertj.core.groups.Tuple.tuple("parameters.p-month", FieldErrorItem.PATTERN));

        // Size & range & NUL errors
        ValidationFailedException bad2 = catchThrowableOfType(ValidationFailedException.class,
                () -> ParameterResolver.resolve(tpl, DATASETS, params("""
                        {"p-str": "a\\u0000b", "p-range": ["2026-06-30", "2026-06-01"], "p-month": "9999-06"}"""),
                        FIXED_CLOCK));
        assertThat(bad2.fieldErrors()).extracting(FieldErrorItem::field, FieldErrorItem::code).containsExactly(
                org.assertj.core.groups.Tuple.tuple("parameters.p-str", FieldErrorItem.PATTERN),
                org.assertj.core.groups.Tuple.tuple("parameters.p-range", FieldErrorItem.RANGE),
                org.assertj.core.groups.Tuple.tuple("parameters.p-month", FieldErrorItem.RANGE));

        // String > 1000 code points -> SIZE; DATE_RANGE wrong length -> SIZE
        ValidationFailedException bad3 = catchThrowableOfType(ValidationFailedException.class,
                () -> ParameterResolver.resolve(tpl, DATASETS, params(
                        "{\"p-str\":\"" + "a".repeat(1001) + "\",\"p-range\":[\"2026-06-01\"]}"), FIXED_CLOCK));
        assertThat(bad3.fieldErrors()).extracting(FieldErrorItem::field, FieldErrorItem::code).containsExactly(
                org.assertj.core.groups.Tuple.tuple("parameters.p-str", FieldErrorItem.SIZE),
                org.assertj.core.groups.Tuple.tuple("parameters.p-range", FieldErrorItem.SIZE));
    }

    @Test
    void formatsTextPartsForBooleanDecimalMultiSelectAndInferredOptionSourceType() {
        Parameter pBool = new Parameter("p-bool", "是否", ParameterType.SINGLE_SELECT, ParameterValueType.BOOLEAN,
                false, null, null);
        Parameter pDec = new Parameter("p-dec", "阈值", ParameterType.SINGLE_SELECT, ParameterValueType.DECIMAL,
                false, null, new FixedDefault(new BigDecimal("12.50")));
        Parameter pMulti = new Parameter("p-multi", "区域", ParameterType.MULTI_SELECT, null, false,
                new OptionSource(1, 104), new FixedDefault(List.of("华东", "华北")));
        ReportTemplate tpl = templateWith(List.of(pBool, pDec, pMulti), List.of(), List.of(
                textPartsCell("c1", new LiteralPart("启用="), new ParameterPart("p-bool"),
                        new LiteralPart(" 阈值="), new ParameterPart("p-dec"),
                        new LiteralPart(" 区域="), new ParameterPart("p-multi"))));

        ParameterResolver.Resolved yes = ParameterResolver.resolve(tpl, DATASETS,
                params("{\"p-bool\":true}"), FIXED_CLOCK);
        assertThat(yes.textValues().get("c1")).isEqualTo("启用=是 阈值=12.50 区域=华东、华北");

        ParameterResolver.Resolved no = ParameterResolver.resolve(tpl, DATASETS,
                params("{\"p-bool\":false}"), FIXED_CLOCK);
        assertThat(no.textValues().get("c1")).isEqualTo("启用=否 阈值=12.50 区域=华东、华北");
    }

    private static ReportTemplate templateWith(List<Parameter> parameters, List<Filter> filters, List<Cell> cells) {
        return new ReportTemplate(1, 1, 1, parameters,
                List.of(new Source("s1", "订单", 1, filters)), cells);
    }

    private static Cell textPartsCell(String id, ReportTemplate.TextPart... parts) {
        return new Cell(id, 1, 1, null, Parent.AUTO, new Text("", List.of(parts)));
    }

    private static Map<String, JsonNode> params(String jsonText) {
        JsonNode node = JSON.readTree(jsonText);
        Map<String, JsonNode> map = new LinkedHashMap<>();
        for (String name : node.propertyNames()) {
            map.put(name, node.get(name));
        }
        return map;
    }
}
