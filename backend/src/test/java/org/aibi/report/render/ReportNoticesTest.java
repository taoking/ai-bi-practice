package org.aibi.report.render;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.aibi.common.type.DataType;
import org.aibi.export.ExcelExporter;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.ReportRows;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.report.render.ReportResult.Notice;
import org.aibi.report.template.Parents;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTemplate.Aggregate;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Expand;
import org.aibi.report.template.ReportTemplate.Group;
import org.aibi.report.template.ReportTemplate.Parent;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTemplate.SourceLink;
import org.aibi.report.template.TemplateValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** What the notices say (架构 §2.15.10). Which groups are unmatched: {@link ReportSourcesRandomTest}. */
class ReportNoticesTest {

    /** Datasets 1 and 2 are in one datasource, 3 in another. Fields: 10 × the dataset + 1 city, 2 month, 3 amount. */
    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Map.of(1L, dataset(1, 7), 2L, dataset(2, 7), 3L,
            dataset(3, 8));
    private static final String TOTALS = "合计格包含它们，按行相加的公式不包含。";

    private static DatasetLookup.Dataset dataset(long id, long datasource) {
        return new DatasetLookup.Dataset(id, datasource, DatasetKind.TABLE, "sample", "t", null, List.of(
                field(10 * id + 1, "city", DataType.STRING, id == 1 ? "城市" : "所在\n城市"),
                field(10 * id + 2, "month", DataType.DATE, " "), field(10 * id + 3, "amount", DataType.DECIMAL, "金额")));
    }

    private static DatasetLookup.Field field(long id, String name, DataType type, String displayName) {
        return new DatasetLookup.Field(id, name, (int) (id % 10), type, false, displayName, FieldRole.DIMENSION, null,
                false);
    }

    // ---- one group --------------------------------------------------------------------------------

    /** City of dataset 1 in A2 and a total of {@code linkedDataset} next to it. */
    private static List<Notice> notices(long linkedDataset, boolean generic, Object[] ownerValues, Object[] linkedValues,
            int... linkedNumbers) {
        ReportTemplate template = new ReportTemplate(1, 2, 2, List.of(new Source("cur", "本月", 1, List.of()),
                new Source("prev", "上\u202E月", linkedDataset, List.of(), List.of(new SourceLink(10 * linkedDataset + 1, "a2")))),
                List.of(group("a2", 2, 1, "cur", 11, null), sum("b2", 2, 2, Parent.AUTO, "prev", linkedDataset)));
        return notices(template, generic, Map.of(
                "cur", new ReportRows(List.of(level(List.of("a2"), 0, numbers(ownerValues.length))),
                        Map.of("a2", ownerValues)),
                "prev", new ReportRows(List.of(level(List.of("a2"), 1, IntStream.of(linkedNumbers)
                        .mapToObj(number -> new int[] {number}).toArray(int[][]::new))), Map.of("a2", linkedValues))));
    }

    private static Object[] values(Object... values) {
        return values;
    }

    @Test
    void namesTheSourceTheFieldAndTheValues() {
        assertThat(notices(2, false, values("上海"), values("上海", "成都", "", null), 1, 2, 3, 4)).containsExactly(
                new Notice("UNMATCHED_GROUPS", "来源“上 月”有 3 组“所在 城市”在表里没有对应的行：成都、空文字、空。" + TOTALS));
    }

    @Test
    void theGenericOneSaysOnlyHowMany() {
        assertThat(notices(2, true, values("上海"), values("上海", "成都", null), 1, 2, 3)).containsExactly(
                new Notice("UNMATCHED_GROUPS", "有 2 组数据在表里没有对应的行。" + TOTALS));
    }

    @Test
    void nothingToSayWhenAllIsMatchedOrThereIsNoData() {
        assertThat(notices(2, false, values("上海", "成都"), values("上海", "成都"), 2)).isEmpty();
        assertThat(notices(3, false, values("上海", "成都"), values("上海", "成都"))).isEmpty();
        assertThat(notices(2, true, values("上海"), values("上海"), 1)).isEmpty();
    }

    @Test
    void atMostTenAreListed() {
        Object[] eleven = IntStream.rangeClosed(1, 11).mapToObj(i -> "v" + i).toArray();
        Object[] ten = IntStream.rangeClosed(1, 10).mapToObj(i -> "v" + i).toArray();

        assertThat(notices(2, false, values(), ten, IntStream.rangeClosed(1, 10).toArray()).getFirst().message())
                .contains("有 10 组").contains("：v1、v2、v3、v4、v5、v6、v7、v8、v9、v10。");
        assertThat(notices(2, false, values(), eleven, IntStream.rangeClosed(1, 11).toArray()).getFirst().message())
                .contains("有 11 组").contains("、v10 等。").doesNotContain("v11");
    }

    // ---- different spellings ----------------------------------------------------------------------

    /** Only between datasources: within one the database has compared them as it does everywhere. */
    @Test
    void anUnmatchedTextThatDiffersOnlyInCaseOrSpaces() {
        for (String other : List.of("EAST", " East", "East ")) {
            assertThat(notices(3, false, values("East"), values("East", other), 2)).singleElement()
                    .extracting(Notice::message).asString().endsWith(TOTALS + "有几组只差大小写或首尾空格。");
        }
        assertThat(notices(3, false, values("East"), values("East", "West"), 2).getFirst().message()).endsWith(TOTALS);
        assertThat(notices(2, false, values("East"), values("East", "EAST"), 2).getFirst().message()).endsWith(TOTALS);
        assertThat(notices(3, true, values("East"), values("East", "EAST"), 2)).containsExactly(
                new Notice("UNMATCHED_GROUPS", "有 1 组数据在表里没有对应的行。" + TOTALS));
    }

    /** The city is matched as it is written; only its month has no row. */
    @Test
    void nothingAboutSpellingsWhenTheTextIsMatched() {
        ReportTemplate template = new ReportTemplate(1, 1, 3, List.of(new Source("cur", "本月", 1, List.of()),
                new Source("prev", "上月", 3, List.of(), List.of(new SourceLink(31, "a1"), new SourceLink(32, "b1")))),
                List.of(group("a1", 1, 1, "cur", 11, null), group("b1", 1, 2, "cur", 12, TimeGrain.MONTH),
                        sum("c1", 1, 3, Parent.AUTO, "prev", 3)));
        Map<String, Object[]> values = Map.of("a1", values("East", "east"), "b1",
                values(LocalDate.of(2026, 5, 1), LocalDate.of(2026, 6, 1)));

        assertThat(notices(template, false, Map.of(
                "cur", new ReportRows(List.of(level(List.of("a1", "b1"), 0, new int[] {1, 1}, new int[] {2, 2})), values),
                "prev", new ReportRows(List.of(level(List.of("a1", "b1"), 1, new int[] {1, 2}, new int[] {2, 2})), values))))
                .containsExactly(new Notice("UNMATCHED_GROUPS",
                        "来源“上月”有 1 组“所在 城市、month”在表里没有对应的行：East / 2026-06。" + TOTALS));
    }

    @Test
    void groupsOfTheOwnerThatTheLinkedDatabaseMayHaveMerged() {
        Object[] cities = {"East", "East ", "North", "South", "east", "south"};
        // East is matched, its other spellings are not; the same for South; North has only one.
        assertThat(notices(3, false, cities, cities, 1, 4)).containsExactly(new Notice("SIMILAR_GROUPS",
                "A2 有几组只差大小写或首尾空格：East、East 、east；South、south。"
                        + "来源“上 月”的数据只对上了其中一部分，可能都算在了一组上，请统一写法。"));
        assertThat(notices(3, true, cities, cities, 1, 4)).containsExactly(new Notice("SIMILAR_GROUPS",
                "表里有几组只差大小写或首尾空格，数据可能都算在了其中一组上。"));
    }

    @Test
    void atMostTenSpellingsOfATextAreListed() {
        // Case variants of a to d, in binary; one more text with ten.
        Object[] cities = Stream.concat(IntStream.range(0, 12).mapToObj(i -> spelling("abcd", i)),
                IntStream.range(0, 10).mapToObj(i -> spelling("wxyz", i))).toArray();

        assertThat(notices(3, false, cities, cities, 1, 13).getFirst().message()).startsWith(
                "A2 有几组只差大小写或首尾空格：abcd、Abcd、aBcd、ABcd、abCd、AbCd、aBCd、ABCd、abcD、AbcD 等 12 种；"
                        + "wxyz、Wxyz、wXyz、WXyz、wxYz、WxYz、wXYz、WXYz、wxyZ、WxyZ。来源");
    }

    /** The text with the letters in upper case that are set in {@code bits}. */
    private static String spelling(String text, int bits) {
        StringBuilder spelling = new StringBuilder(text);
        for (int i = 0; i < text.length(); i++) {
            if ((bits >> i & 1) == 1) {
                spelling.setCharAt(i, Character.toUpperCase(text.charAt(i)));
            }
        }
        return spelling.toString();
    }

    // ---- as long as they get ----------------------------------------------------------------------

    /** Two UTF-16 units each, which is what Excel counts. */
    private static final String WIDE = "\uD83D\uDE00".repeat(60);

    @Test
    void manyLongSpellingsFitIntoACellOfExcel() {
        Object[] cities = IntStream.range(0, 11 * 40)
                .mapToObj(i -> spelling("abcdefghij", i % 40) + (char) ('一' + i / 40) + WIDE).toArray();

        String message = notices(3, false, cities, cities, IntStream.range(0, 11).map(i -> i * 40 + 1).toArray())
                .getFirst().message();

        assertThat(message).contains(" 等 40 种；").endsWith(" 等。来源“上 月”的数据只对上了其中一部分，可能都算在了一组上，请统一写法。");
        assertThat(message.length()).isLessThanOrEqualTo(ExcelExporter.MAX_CELL_TEXT_LENGTH);
    }

    /** A city of dataset 1, below it 199 times that of the linked dataset: each combination has 200 values. */
    @Test
    void combinationsOfManyLongValuesFitIntoACellOfExcel() {
        String name = "\uD83D\uDE00".repeat(64);
        Map<Long, DatasetLookup.Dataset> datasets = Map.of(1L, dataset(1, 7), 2L, new DatasetLookup.Dataset(2, 7,
                DatasetKind.TABLE, "sample", "t", null, List.of(field(21, "city", DataType.STRING, name))));
        List<Cell> cells = new ArrayList<>(List.of(group("g1", 1, 1, "cur", 11, null)));
        for (int i = 2; i <= 200; i++) {
            cells.add(new Cell("g" + i, i, 1, Expand.DOWN, new Parent(Parent.Mode.CELL, "g" + (i - 1)),
                    new Group("prev", 21, null, SortDirection.ASC)));
        }
        ReportTemplate template = new ReportTemplate(1, 200, 1, List.of(new Source("cur", "本月", 1, List.of()),
                new Source("prev", name, 2, List.of(), List.of(new SourceLink(21, "g1")))), cells);
        List<String> keys = cells.stream().map(Cell::id).toList();
        Object[] linked = IntStream.rangeClosed(1, 11).mapToObj(i -> i + WIDE).toArray();
        Parents parents = TemplateValidator.validate(template, datasets);
        Map<String, ReportRows> rows = Map.of(
                "cur", new ReportRows(List.of(level(List.of("g1"), 0)), Map.of("g1", values())),
                "prev", new ReportRows(List.of(level(keys, 0, IntStream.rangeClosed(1, 11)
                        .mapToObj(i -> IntStream.range(0, 200).map(ignored -> i).toArray()).toArray(int[][]::new))),
                        keys.stream().collect(Collectors.toMap(key -> key, key -> linked))));

        String message = ReportLayout.layout(template, parents, List.of(), QueryPlan.of(template, parents, datasets), rows, datasets,
                Map.of(), 1000, false, Instant.EPOCH).notices().getFirst().message();

        assertThat(message).contains("”有 11 组“" + name + "、").contains("…”在表里没有对应的行：1\uD83D\uDE00")
                .endsWith("…。" + TOTALS);
        assertThat(message.length()).isBetween(2 * ReportNotices.MAX_LIST_LENGTH, ExcelExporter.MAX_CELL_TEXT_LENGTH);
        // No half of a pair where it is cut.
        assertThat(message.codePoints()).noneMatch(c -> c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE);
    }

    @Test
    void noSuchNoticeWhenAllOrNoneAreMatchedOrTheDatabaseMatched() {
        Object[] cities = {"East", "east", null, ""};
        assertThat(notices(3, false, cities, cities, 1, 2)).isEmpty();
        assertThat(notices(3, false, cities, cities, 3)).isEmpty();
        assertThat(notices(2, false, cities, cities, 1)).isEmpty();
    }

    // ---- several groups and sources ---------------------------------------------------------------

    /**
     * City and month in rows 2 and city alone in E2, both of {@code cur}; {@code prev} and {@code next} next to each. Only
     * the finest combinations count: those of a city with a month and the city of the other block.
     */
    @Test
    void oneForEachSourceAndBlockInTheirOrder() {
        List<SourceLink> prevLinks = List.of(new SourceLink(21, "a2"), new SourceLink(22, "b2"), new SourceLink(21, "e2"));
        ReportTemplate template = new ReportTemplate(1, 2, 7, List.of(
                new Source("next", "下月", 2, List.of(), prevLinks), new Source("cur", "本月", 1, List.of()),
                new Source("prev", "上月", 2, List.of(), prevLinks)),
                List.of(group("a2", 2, 1, "cur", 11, null), group("b2", 2, 2, "cur", 12, TimeGrain.MONTH),
                        sum("c2", 2, 3, Parent.AUTO, "prev", 2),
                        new Cell("e2", 2, 5, Expand.DOWN, new Parent(Parent.Mode.NONE, null),
                                new Group("cur", 11, null, SortDirection.ASC)),
                        sum("f2", 2, 6, Parent.AUTO, "prev", 2),
                        sum("d2", 2, 4, new Parent(Parent.Mode.CELL, "a2"), "prev", 2),
                        sum("g2", 2, 7, Parent.AUTO, "next", 2)));
        Object[] months = {LocalDate.of(2026, 5, 1), LocalDate.of(2026, 6, 1)};
        ReportRows rows = new ReportRows(List.of(level(List.of("a2", "b2"), 0, new int[] {1, 1}, new int[] {2, 2}),
                level(List.of("e2"), 0, new int[] {1})),
                Map.of("a2", values("上海", "成都"), "b2", months, "e2", values("上海")));
        Parents parents = TemplateValidator.validate(template, DATASETS);
        QueryPlan plan = QueryPlan.of(template, parents, DATASETS);
        Map<String, Object[]> linkedValues = Map.of("a2", values("上海", "成都"), "b2", months, "e2",
                values("上海", "成都"));

        List<Notice> notices = notices(template, false, Map.of("cur", rows,
                "prev", new ReportRows(plan.source("prev").levels().stream().map(level -> level.groupKeys().size() == 2
                        // 上海 has both months in prev, but only May in the report; 成都 only June in both.
                        ? level(level.groupKeys(), 1, new int[] {1, 1}, new int[] {1, 2}, new int[] {2, 2})
                        : level(level.groupKeys(), 1, new int[] {1}, new int[] {2})).toList(), linkedValues),
                "next", new ReportRows(plan.source("next").levels().stream()
                        .map(level -> level(level.groupKeys(), 1, new int[] {2})).toList(), linkedValues)));

        assertThat(notices).extracting(Notice::message).containsExactly(
                "来源“下月”有 1 组“所在 城市”在表里没有对应的行：成都。" + TOTALS,
                "来源“上月”有 1 组“所在 城市、month”在表里没有对应的行：上海 / 2026-06。" + TOTALS,
                "来源“上月”有 1 组“所在 城市”在表里没有对应的行：成都。" + TOTALS);
    }

    // ---- values -----------------------------------------------------------------------------------

    static Stream<Arguments> formats() {
        LocalDate day = LocalDate.of(2026, 5, 4);
        return Stream.of(
                Arguments.of(null, null, "空"),
                Arguments.of("", null, "空文字"),
                Arguments.of("a\r\nb\u0000c\u202Ed", null, "a  b c d"),
                Arguments.of("中".repeat(50), null, "中".repeat(50)),
                Arguments.of("\uD83D\uDE00".repeat(51), null, "\uD83D\uDE00".repeat(49) + "…"),
                Arguments.of(true, null, "是"),
                Arguments.of(12L, null, "12"),
                Arguments.of(new BigDecimal("1E+3"), null, "1000"),
                Arguments.of(new BigDecimal("12.50"), null, "12.5"),
                Arguments.of(day, null, "2026-05-04"),
                Arguments.of(day, TimeGrain.DAY, "2026-05-04"),
                Arguments.of(day, TimeGrain.WEEK, "2026-05-04 周"),
                Arguments.of(day, TimeGrain.MONTH, "2026-05"),
                Arguments.of(day, TimeGrain.QUARTER, "2026 Q2"),
                Arguments.of(day, TimeGrain.YEAR, "2026"),
                Arguments.of(day.atStartOfDay(), TimeGrain.MONTH, "2026-05"),
                Arguments.of(LocalDateTime.of(2026, 5, 4, 3, 2, 1), null, "2026-05-04 03:02:01"));
    }

    @ParameterizedTest
    @MethodSource("formats")
    void valuesLookAsInTheReport(Object value, TimeGrain grain, String expected) {
        assertThat(ReportNotices.format(value, grain)).isEqualTo(expected);
    }

    // ---- helpers ----------------------------------------------------------------------------------

    private static List<Notice> notices(ReportTemplate template, boolean generic, Map<String, ReportRows> rowsBySource) {
        Parents parents = TemplateValidator.validate(template, DATASETS);
        return ReportLayout.layout(template, parents, List.of(), QueryPlan.of(template, parents, DATASETS), rowsBySource, DATASETS,
                Map.of(), 1000, generic, Instant.EPOCH).notices();
    }

    private static Cell group(String id, int row, int column, String source, long field, TimeGrain grain) {
        return new Cell(id, row, column, Expand.DOWN, Parent.AUTO, new Group(source, field, grain, SortDirection.ASC));
    }

    private static Cell sum(String id, int row, int column, Parent parent, String source, long dataset) {
        return new Cell(id, row, column, null, parent, new Aggregate(source, 10 * dataset + 3, Aggregation.SUM));
    }

    private static int[][] numbers(int count) {
        return IntStream.rangeClosed(1, count).mapToObj(number -> new int[] {number}).toArray(int[][]::new);
    }

    private static ReportRows.LevelRows level(List<String> keys, int measures, int[]... numbers) {
        return new ReportRows.LevelRows(keys, Stream.of(numbers).map(row -> new ReportRows.Row(row,
                IntStream.range(0, 3 * measures).mapToObj(i -> (Object) BigDecimal.ONE).toArray())).toList());
    }
}
