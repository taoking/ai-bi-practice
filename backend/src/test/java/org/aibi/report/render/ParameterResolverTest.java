package org.aibi.report.render;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.tuple;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.query.QueryService;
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
import org.aibi.report.template.ReportTooLargeDetails;
import org.aibi.report.template.Templates;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.NullNode;

/** Unit tests for {@link ParameterResolver}: defaults, relative dates, validation, offsets and text interpolation. */
class ParameterResolverTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Templates.fixtureDatasets();
    private static final LocalDate TODAY = LocalDate.of(2026, 6, 15);

    @Test
    void rejectsUnknownParameterIds() {
        ReportTemplate tpl = new ReportTemplate(1, 1, 1, List.of(), List.of());

        ValidationFailedException ex = catchThrowableOfType(ValidationFailedException.class,
                () -> ParameterResolver.resolve(tpl, DATASETS, params("{\"ghost\":\"x\"}"), TODAY));

        assertThat(ex.fieldErrors()).extracting(FieldErrorItem::field, FieldErrorItem::code)
                .containsExactly(tuple("parameters.ghost", "NOT_FOUND"));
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
    void resolvesAllRelativeDateRangePresets(RelativePreset preset, String expectedStart, String expectedEnd) {
        Parameter p = new Parameter("p-range", "日期", ParameterType.DATE_RANGE, null, true, null,
                new RelativeDefault(preset));
        ReportTemplate tpl = templateWith(List.of(p),
                List.of(new Filter(102, FilterOperator.BETWEEN, List.of(), "p-range", null)),
                List.of(textPartsCell("c1", new ParameterPart("p-range"))));

        ParameterResolver.Resolved resolved = ParameterResolver.resolve(tpl, DATASETS, null, TODAY);

        ReportQuery.Filter filter = resolved.sourceFilters().get("s1").getFirst();
        assertThat(filter.operator()).isEqualTo(FilterOperator.BETWEEN);
        assertThat(filter.values()).extracting(JsonNode::asString).containsExactly(expectedStart, expectedEnd);
        assertThat(text(tpl, resolved)).isEqualTo(expectedStart + " ~ " + expectedEnd);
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

        ParameterResolver.Resolved resolved = ParameterResolver.resolve(tpl, DATASETS, null, TODAY);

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
        assertThat(text(tpl, resolved)).isEqualTo("2026-06/2026-05");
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
                params("{\"p-range\":[\"2026-03-01\",\"2026-03-31\"]}"), TODAY);
        assertThat(both.sourceFilters().get("s1").getFirst().operator()).isEqualTo(FilterOperator.BETWEEN);
        assertThat(both.sourceFilters().get("s1").getFirst().values()).extracting(JsonNode::asString)
                .containsExactly("2026-02-01", "2026-02-28");
        assertThat(text(tpl, both)).isEqualTo("2026-03-01 ~ 2026-03-31");

        // Open-ended start only -> GTE, text "start 起"
        ParameterResolver.Resolved startOnly = ParameterResolver.resolve(tpl, DATASETS,
                params("{\"p-range\":[\"2026-03-31\",null]}"), TODAY);
        assertThat(startOnly.sourceFilters().get("s1").getFirst().operator()).isEqualTo(FilterOperator.GTE);
        assertThat(startOnly.sourceFilters().get("s1").getFirst().values()).extracting(JsonNode::asString)
                .containsExactly("2026-02-28");
        assertThat(text(tpl, startOnly)).isEqualTo("2026-03-31 起");

        // Open-ended end only -> LTE, text "至 end"
        ParameterResolver.Resolved endOnly = ParameterResolver.resolve(tpl, DATASETS,
                params("{\"p-range\":[null,\"2026-03-31\"]}"), TODAY);
        assertThat(endOnly.sourceFilters().get("s1").getFirst().operator()).isEqualTo(FilterOperator.LTE);
        assertThat(endOnly.sourceFilters().get("s1").getFirst().values()).extracting(JsonNode::asString)
                .containsExactly("2026-02-28");
        assertThat(text(tpl, endOnly)).isEqualTo("至 2026-03-31");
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

        ParameterResolver.Resolved resolved = ParameterResolver.resolve(tpl, DATASETS, cleared, TODAY);

        assertThat(resolved.sourceFilters().get("s1")).isEmpty();
        assertThat(text(tpl, resolved)).isEqualTo("||");

        // Same explicit clear on a required parameter fails with REQUIRED even when defaultValue exists.
        Parameter pReq = new Parameter("p-req", "必填月", ParameterType.MONTH, null, true, null,
                new FixedDefault("2026-06"));
        ReportTemplate reqTpl = templateWith(List.of(pReq), List.of(), List.of());
        ValidationFailedException ex = catchThrowableOfType(ValidationFailedException.class,
                () -> ParameterResolver.resolve(reqTpl, DATASETS, params("{\"p-req\":null}"), TODAY));
        assertThat(ex.fieldErrors()).extracting(FieldErrorItem::field, FieldErrorItem::code)
                .containsExactly(tuple("parameters.p-req", FieldErrorItem.REQUIRED));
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
                         "p-range": ["2026-02-30", "2026-03-01"], "p-month": "2026-13"}"""), TODAY));
        assertThat(bad1.fieldErrors()).extracting(FieldErrorItem::field, FieldErrorItem::code).containsExactly(
                tuple("parameters.p-str", FieldErrorItem.TYPE_MISMATCH),
                tuple("parameters.p-int", FieldErrorItem.TYPE_MISMATCH),
                tuple("parameters.p-bool", FieldErrorItem.TYPE_MISMATCH),
                tuple("parameters.p-multi", FieldErrorItem.TYPE_MISMATCH),
                tuple("parameters.p-range", FieldErrorItem.PATTERN),
                tuple("parameters.p-month", FieldErrorItem.PATTERN));

        // Size & range & NUL errors
        ValidationFailedException bad2 = catchThrowableOfType(ValidationFailedException.class,
                () -> ParameterResolver.resolve(tpl, DATASETS, params("""
                        {"p-str": "a\\u0000b", "p-range": ["2026-06-30", "2026-06-01"], "p-month": "9999-06"}"""),
                        TODAY));
        assertThat(bad2.fieldErrors()).extracting(FieldErrorItem::field, FieldErrorItem::code).containsExactly(
                tuple("parameters.p-str", FieldErrorItem.PATTERN),
                tuple("parameters.p-range", FieldErrorItem.RANGE),
                tuple("parameters.p-month", FieldErrorItem.RANGE));

        // String > 1000 characters -> SIZE; DATE_RANGE wrong length -> SIZE
        ValidationFailedException bad3 = catchThrowableOfType(ValidationFailedException.class,
                () -> ParameterResolver.resolve(tpl, DATASETS, params(
                        "{\"p-str\":\"" + "a".repeat(1001) + "\",\"p-range\":[\"2026-06-01\"]}"), TODAY));
        assertThat(bad3.fieldErrors()).extracting(FieldErrorItem::field, FieldErrorItem::code).containsExactly(
                tuple("parameters.p-str", FieldErrorItem.SIZE),
                tuple("parameters.p-range", FieldErrorItem.SIZE));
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
                params("{\"p-bool\":true}"), TODAY);
        assertThat(text(tpl, yes)).isEqualTo("启用=是 阈值=12.50 区域=华东、华北");

        ParameterResolver.Resolved no = ParameterResolver.resolve(tpl, DATASETS,
                params("{\"p-bool\":false}"), TODAY);
        assertThat(text(tpl, no)).isEqualTo("启用=否 阈值=12.50 区域=华东、华北");
    }

    // ---- month ends and daylight saving time, more offsets, multi-select ----------------------------

    @Test
    void theMonthsFollowTodayOnTheFirstDayOfAMonth() {
        ReportTemplate tpl = templateWith(List.of(
                new Parameter("p-this", "本月", ParameterType.DATE_RANGE, null, true, null,
                        new RelativeDefault(RelativePreset.THIS_MONTH)),
                new Parameter("p-last", "上月", ParameterType.DATE_RANGE, null, true, null,
                        new RelativeDefault(RelativePreset.LAST_MONTH)),
                new Parameter("p-month", "月份", ParameterType.MONTH, null, true, null,
                        new RelativeDefault(RelativePreset.THIS_MONTH)),
                new Parameter("p-last-month", "上个月份", ParameterType.MONTH, null, true, null,
                        new RelativeDefault(RelativePreset.LAST_MONTH))),
                List.of(), List.of(textPartsCell("c1", new ParameterPart("p-this"), new LiteralPart("|"),
                        new ParameterPart("p-last"), new LiteralPart("|"), new ParameterPart("p-month"),
                        new LiteralPart("|"), new ParameterPart("p-last-month"))));

        assertThat(text(tpl, ParameterResolver.resolve(tpl, DATASETS, null, LocalDate.of(2026, 7, 1))))
                .isEqualTo("2026-07-01 ~ 2026-07-31|2026-06-01 ~ 2026-06-30|2026-07|2026-06");
    }

    /** The day after New York changed its clocks, a day of 23 or 25 hours: days are counted on the calendar. */
    @ParameterizedTest
    @CsvSource({
            "2026-03-09, 2026-03-08, 2026-03-03",
            "2026-11-02, 2026-11-01, 2026-10-27"})
    void daysAreCountedOnTheCalendarAfterAClockChange(LocalDate today, String yesterday, String weekStart) {
        ReportTemplate tpl = templateWith(List.of(
                new Parameter("p-yesterday", "昨天", ParameterType.DATE_RANGE, null, true, null,
                        new RelativeDefault(RelativePreset.YESTERDAY)),
                new Parameter("p-week", "最近 7 天", ParameterType.DATE_RANGE, null, true, null,
                        new RelativeDefault(RelativePreset.LAST_7_DAYS))),
                List.of(), List.of(textPartsCell("c1", new ParameterPart("p-yesterday"), new LiteralPart("|"),
                        new ParameterPart("p-week"))));

        assertThat(text(tpl, ParameterResolver.resolve(tpl, DATASETS, null, today)))
                .isEqualTo(yesterday + " ~ " + yesterday + "|" + weekStart + " ~ " + today);
    }

    @ParameterizedTest
    @CsvSource({
            "DAY,   -1,  2026-03-01, 2026-03-31, 2026-02-28, 2026-03-30",
            "DAY,   30,  2026-12-15, 2026-12-31, 2027-01-14, 2027-01-30",
            "YEAR,  -1,  2024-02-29, 2024-03-31, 2023-02-28, 2023-03-31",
            "YEAR,  -4,  2024-02-29, 2024-02-29, 2020-02-29, 2020-02-29",
            "YEAR,  -1,  0002-01-01, 0002-12-31, 0001-01-01, 0001-12-31",
            "DAY,    1,  9999-12-29, 9999-12-30, 9999-12-30, 9999-12-31"})
    void dateRangeOffsetsByDayAndYear(DateOffsetUnit unit, int amount, String start, String end, String expectedStart,
            String expectedEnd) {
        assertShifted(unit, amount, start, end, expectedStart, expectedEnd);
    }

    private static void assertShifted(DateOffsetUnit unit, int amount, String start, String end, String expectedStart,
            String expectedEnd) {
        ReportQuery.Filter filter = ParameterResolver.resolve(rangeTemplate(unit, amount), DATASETS,
                params("{\"p-range\":[\"" + start + "\",\"" + end + "\"]}"), TODAY).sourceFilters().get("s1")
                .getFirst();

        assertThat(filter.operator()).isEqualTo(FilterOperator.BETWEEN);
        assertThat(filter.values()).extracting(JsonNode::asString).containsExactly(expectedStart, expectedEnd);
    }

    /** From the 1st to the last day of a month, one month or more: the end is again the last day (#584). */
    @ParameterizedTest
    @CsvSource({
            "MONTH, -1,  2026-06-01, 2026-06-30, 2026-05-01, 2026-05-31",
            "MONTH, -1,  2026-02-01, 2026-02-28, 2026-01-01, 2026-01-31",
            "MONTH, -1,  2026-03-01, 2026-03-31, 2026-02-01, 2026-02-28",
            "MONTH,  1,  2024-01-01, 2024-01-31, 2024-02-01, 2024-02-29",
            "MONTH, -3,  2026-04-01, 2026-06-30, 2026-01-01, 2026-03-31",
            "MONTH,  2,  2025-11-01, 2026-02-28, 2026-01-01, 2026-04-30",
            "YEAR,  -1,  2024-02-01, 2024-02-29, 2023-02-01, 2023-02-28",
            "YEAR,   1,  2024-02-01, 2024-02-29, 2025-02-01, 2025-02-28",
            "YEAR,   1,  2023-02-01, 2023-02-28, 2024-02-01, 2024-02-29",
            "YEAR,  -1,  2025-02-01, 2025-02-28, 2024-02-01, 2024-02-29",
            "MONTH,  0,  2026-06-01, 2026-06-30, 2026-06-01, 2026-06-30",
            "MONTH,  1,  9999-11-01, 9999-11-30, 9999-12-01, 9999-12-31"})
    void wholeMonthsStayWholeWhenShiftedByMonthsOrYears(DateOffsetUnit unit, int amount, String start, String end,
            String expectedStart, String expectedEnd) {
        assertShifted(unit, amount, start, end, expectedStart, expectedEnd);
    }

    /**
     * Each end on its own, clamped to the length of the month. 29 February in a leap year is the last day, 28 February
     * is not; a range that only becomes whole by the offset does not count.
     */
    @ParameterizedTest
    @CsvSource({
            "MONTH, -1,  2026-06-01, 2026-06-15, 2026-05-01, 2026-05-15",
            "MONTH, -1,  2026-06-15, 2026-06-30, 2026-05-15, 2026-05-30",
            "MONTH, -1,  2026-06-02, 2026-06-30, 2026-05-02, 2026-05-30",
            "MONTH, -1,  2024-02-01, 2024-02-28, 2024-01-01, 2024-01-28",
            "MONTH,  1,  2026-01-01, 2026-01-28, 2026-02-01, 2026-02-28",
            "MONTH, -3,  2026-04-15, 2026-06-30, 2026-01-15, 2026-03-30",
            "YEAR,   1,  2023-02-02, 2023-02-28, 2024-02-02, 2024-02-28",
            "DAY,   -1,  2026-06-01, 2026-06-30, 2026-05-31, 2026-06-29",
            "DAY,  -30,  2026-07-01, 2026-07-31, 2026-06-01, 2026-07-01",
            "DAY,   30,  2026-06-01, 2026-06-30, 2026-07-01, 2026-07-30"})
    void otherRangesAreShiftedEndByEnd(DateOffsetUnit unit, int amount, String start, String end,
            String expectedStart, String expectedEnd) {
        assertShifted(unit, amount, start, end, expectedStart, expectedEnd);
    }

    @ParameterizedTest
    @CsvSource({"MONTH, -1, 2026-05-30", "YEAR, -1, 2025-06-30"})
    void aRangeWithoutAStartIsNotAWholeMonth(DateOffsetUnit unit, int amount, String expectedEnd) {
        ReportQuery.Filter filter = ParameterResolver.resolve(rangeTemplate(unit, amount), DATASETS,
                params("{\"p-range\":[null,\"2026-06-30\"]}"), TODAY).sourceFilters().get("s1").getFirst();

        assertThat(filter.operator()).isEqualTo(FilterOperator.LTE);
        assertThat(filter.values()).extracting(JsonNode::asString).containsExactly(expectedEnd);
    }

    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {
            "DAY,   -1, '\"0001-01-01\"', '\"0001-01-02\"'",
            "MONTH, -1, '\"0001-01-31\"', null",
            "YEAR,  -1, '\"0001-12-31\"', '\"0002-12-31\"'",
            "DAY,    1, '\"9999-12-30\"', '\"9999-12-31\"'",
            "MONTH,  1, null, '\"9999-12-01\"'",
            "YEAR,   1, '\"9998-01-01\"', '\"9999-01-01\"'"})
    void refusesDateRangeOffsetsBeyondTheSupportedYears(DateOffsetUnit unit, int amount, String start, String end) {
        ValidationFailedException refused = catchThrowableOfType(ValidationFailedException.class,
                () -> ParameterResolver.resolve(rangeTemplate(unit, amount), DATASETS,
                        params("{\"p-range\":[" + start + "," + end + "]}"), TODAY));

        assertThat(refused).isNotNull();
        assertThat(refused.fieldErrors()).extracting(FieldErrorItem::field, FieldErrorItem::code)
                .containsExactly(tuple("parameters.p-range", FieldErrorItem.RANGE));
    }

    private static ReportTemplate rangeTemplate(DateOffsetUnit unit, int amount) {
        return templateWith(List.of(new Parameter("p-range", "范围", ParameterType.DATE_RANGE, null, false, null, null)),
                List.of(new Filter(102, FilterOperator.BETWEEN, List.of(), "p-range", new DateOffset(unit, amount))),
                List.of());
    }

    @ParameterizedTest
    @EnumSource(value = FilterOperator.class, names = {"IN", "NOT_IN"})
    void multiSelectExpandsToListFiltersOfUpToAThousandValues(FilterOperator operator) {
        ReportTemplate tpl = selectTemplate(ParameterType.MULTI_SELECT, operator);
        assertThat(filters(tpl, "[\"华东\",\"华北\"]")).singleElement().satisfies(filter -> {
            assertThat(filter.fieldId()).isEqualTo(104);
            assertThat(filter.operator()).isEqualTo(operator);
            assertThat(filter.values()).extracting(JsonNode::asString).containsExactly("华东", "华北");
        });

        ArrayNode thousand = JSON.createArrayNode();
        for (int i = 0; i < 1000; i++) {
            thousand.add("v" + i);
        }
        List<ReportQuery.Filter> filters = filters(tpl, thousand.toString());
        assertThat(filters.getFirst().values()).hasSize(1000);
        assertThat(QueryService.checkFilters(DATASETS.get(1L).fields(), filters)).isEmpty();
        assertRefused(tpl, thousand.add("v1000").toString(), FieldErrorItem.SIZE);

        assertRefused(tpl, "[\"华东\",null]", FieldErrorItem.TYPE_MISMATCH);
    }

    /** UTF-16 characters, of which an emoji has two, as in {@code SpecValidator}. Otherwise the query fails with 500. */
    @ParameterizedTest
    @CsvSource({"SINGLE_SELECT, EQ", "MULTI_SELECT, IN"})
    void stringValuesHaveTheLengthLimitOfFilterValues(ParameterType type, FilterOperator operator) {
        ReportTemplate tpl = selectTemplate(type, operator);
        String format = type == ParameterType.MULTI_SELECT ? "[\"华东\",\"%s\"]" : "\"%s\"";
        String longest = "😀".repeat(500);

        List<ReportQuery.Filter> filters = filters(tpl, format.formatted(longest));
        assertThat(filters.getFirst().values().getLast().asString()).isEqualTo(longest);
        assertThat(QueryService.checkFilters(DATASETS.get(1L).fields(), filters)).isEmpty();

        assertRefused(tpl, format.formatted(longest + "a"), FieldErrorItem.SIZE);
    }

    private static ReportTemplate selectTemplate(ParameterType type, FilterOperator operator) {
        return templateWith(List.of(new Parameter("p1", "区域", type, ParameterValueType.STRING, false, null, null)),
                List.of(new Filter(104, operator, List.of(), "p1", null)), List.of());
    }

    private static List<ReportQuery.Filter> filters(ReportTemplate tpl, String value) {
        return ParameterResolver.resolve(tpl, DATASETS, params("{\"p1\":" + value + "}"), TODAY).sourceFilters()
                .get("s1");
    }

    private static void assertRefused(ReportTemplate tpl, String value, String code) {
        ValidationFailedException refused = catchThrowableOfType(ValidationFailedException.class,
                () -> filters(tpl, value));
        assertThat(refused).isNotNull();
        assertThat(refused.fieldErrors()).extracting(FieldErrorItem::field, FieldErrorItem::code)
                .containsExactly(tuple("parameters.p1", code));
    }

    // ---- the total length of texts -----------------------------------------------------------------

    @Test
    void textsTogetherMayHaveTenMillionCharacters() {
        // Literals and parameter values count, over all cells: 9 × 1,000,000 + 999,998 + 2.
        List<Cell> cells = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            cells.add(textPartsCell("m" + i, new ParameterPart("p-million")));
        }
        cells.add(textPartsCell("rest", new ParameterPart("p-rest"), new LiteralPart("年")));
        cells.add(textPartsCell("last", new LiteralPart("月")));
        ReportTemplate tpl = templateWith(List.of(stringParameter("p-million"), stringParameter("p-rest")), List.of(), cells);
        String million = "x".repeat(1_000_000);

        Map<String, String> texts = ParameterResolver.interpolateTexts(tpl, resolved(
                Map.of("p-million", million, "p-rest", "x".repeat(999_998))));
        assertThat(texts).hasSize(11);
        assertThat(texts.values().stream().mapToInt(String::length).sum()).isEqualTo(10_000_000);

        assertTextsTooLong(tpl, Map.of("p-million", million, "p-rest", "x".repeat(999_999)));
    }

    /** Measuring the finished text would be too late: this one would have a billion characters. */
    @Test
    void stopsBuildingATextAtTheLimit() {
        AtomicInteger read = new AtomicInteger();
        String thousand = "x".repeat(1000);
        List<Object> endless = new AbstractList<>() {
            @Override
            public Object get(int index) {
                assertThat(read.incrementAndGet()).as("values read").isLessThanOrEqualTo(10_000);
                return thousand;
            }

            @Override
            public int size() {
                return 1_000_000;
            }
        };
        ReportTemplate tpl = templateWith(List.of(new Parameter("p1", "区域", ParameterType.MULTI_SELECT,
                ParameterValueType.STRING, false, null, null)), List.of(),
                List.of(textPartsCell("c1", new ParameterPart("p1"))));

        assertTextsTooLong(tpl, Map.of("p1", endless));
        // 9990 values and separators are 9,999,990 characters.
        assertThat(read).hasValue(9991);
    }

    private static void assertTextsTooLong(ReportTemplate tpl, Map<String, Object> values) {
        ApiException refused = catchThrowableOfType(ApiException.class,
                () -> ParameterResolver.interpolateTexts(tpl, resolved(values)));
        assertThat(refused).isNotNull();
        assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_TOO_LARGE);
        assertThat(refused.details()).isEqualTo(
                new ReportTooLargeDetails(ReportTooLargeDetails.Limit.RESULT_TEXT_LENGTH, 10_000_000, null));
    }

    private static Parameter stringParameter(String id) {
        return new Parameter(id, id, ParameterType.SINGLE_SELECT, ParameterValueType.STRING, false, null, null);
    }

    private static ParameterResolver.Resolved resolved(Map<String, Object> values) {
        return new ParameterResolver.Resolved(values, Map.of());
    }

    @Test
    void resolvedLeavesValuesOutOfToString() {
        ReportTemplate tpl = selectTemplate(ParameterType.SINGLE_SELECT, FilterOperator.EQ);

        assertThat(ParameterResolver.resolve(tpl, DATASETS, params("{\"p1\":\"机密客户\"}"), TODAY).toString())
                .doesNotContain("机密客户").contains("p1").contains("fieldId=104");
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private static String text(ReportTemplate tpl, ParameterResolver.Resolved resolved) {
        return ParameterResolver.interpolateTexts(tpl, resolved).get("c1");
    }

    private static ReportTemplate templateWith(List<Parameter> parameters, List<Filter> filters, List<Cell> cells) {
        return new ReportTemplate(1, 1, 1, parameters, List.of(),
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
