package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.aibi.report.template.TemplateParser;
import org.aibi.report.template.Templates.Sample;

import tools.jackson.databind.JsonNode;

/** A rendered report against the {@code expect} of its sample; see the README of the samples. */
final class SampleExpectations {

    private static final Pattern NOTICE = Pattern.compile("来源“(.*?)”有 (\\d+) 组“(.*?)”在表里没有对应的行：(.*?)( 等)?。"
            + "合计格包含它们，按行相加的公式不包含。");

    private final JsonNode expect;
    private final JsonNode template;
    private final JsonNode result;
    private final Map<String, String> cells;
    /** The first and the last row of the template that repeat. */
    private final int first;
    private final int last;
    /** How many rows the result has more than the template. */
    private final int added;

    private SampleExpectations(Sample sample, JsonNode result) {
        this.expect = sample.expect();
        this.template = sample.template();
        this.result = result;
        this.cells = cells(result);
        Set<Integer> repeating = new HashSet<>();
        for (JsonNode cell : template.get("cells")) {
            if (cell.path("expand").asString("").equals("DOWN") || !expect.get("leftParents").get(name(cell)).isNull()) {
                repeating.add(cell.get("row").asInt());
            }
        }
        // Without any, all rows are where the template has them.
        int rowCount = template.get("rowCount").asInt();
        this.first = repeating.stream().min(Integer::compare).orElse(rowCount + 1);
        this.last = repeating.stream().max(Integer::compare).orElse(rowCount);
        this.added = result.get("rowCount").asInt() - template.get("rowCount").asInt();
    }

    /** Everything that {@code expect} has numbers for. */
    static void assertMatches(Sample sample, JsonNode result) {
        new SampleExpectations(sample, result).assertMatches();
    }

    private void assertMatches() {
        if (expect.has("rowCount")) {
            assertThat(result.get("rowCount").asInt()).isEqualTo(expect.get("rowCount").asInt());
        }
        assertThat(result.get("columnCount").asInt()).isEqualTo(expect.get("columnCount").asInt());
        expect.path("cells").forEachEntry((name, value) -> {
            // What is below the repeating rows has moved.
            int row = row(name) > last ? row(name) + added : row(name);
            assertThat(cells.get(column(name) + row)).as(name).isEqualTo(text(value));
        });
        expect.path("rows").forEachEntry((group, rows) -> rows.forEachEntry((key, others) -> {
            int row = IntStream.rangeClosed(first, last + added)
                    .filter(i -> key.equals(cells.get(column(group) + i) == null ? "" : cells.get(column(group) + i)))
                    .findFirst().orElseThrow(() -> new AssertionError("no row " + key));
            others.forEachEntry((name, value) ->
                    assertThat(cells.get(column(name) + row)).as(name + " of " + key).isEqualTo(text(value)));
        }));
        Map<String, String> covered = covered();
        expect.path("copies").forEach(copy -> assertThat(IntStream.rangeClosed(first, last + added).boxed())
                .as("a row with %s", copy).anyMatch(row -> copy.properties().stream()
                        .allMatch(entry -> text(entry.getValue()).equals(covered.get(column(entry.getKey()) + row)))));
        if (expect.has("firstRow")) {
            assertFirstRow(expect.get("firstRow"));
        }
        expect.path("sums").forEachEntry((name, value) -> {
            BigDecimal sum = IntStream.rangeClosed(first, last + added).mapToObj(i -> cells.get(column(name) + i))
                    .filter(cell -> cell != null).map(BigDecimal::new).reduce(BigDecimal.ZERO, BigDecimal::add);
            assertThat(sum).as("sum of " + name).isEqualByComparingTo(value.asString());
        });
        assertConditionStyles();
        if (expect.has("notices")) {
            assertNotices();
        }
    }

    /** What the conditions made of the copy that {@code at} names, by the values of its groups. */
    private void assertConditionStyles() {
        for (JsonNode copy : expect.path("conditionStyles")) {
            int row = 0;
            int keyColumn = 0;
            int column = 0;
            for (Map.Entry<String, JsonNode> group : copy.get("at").properties()) {
                String value = text(group.getValue());
                boolean down = template.get("cells").valueStream().filter(cell -> name(cell).equals(group.getKey()))
                        .findFirst().orElseThrow().get("expand").asString().equals("DOWN");
                int from = down ? first : group.getKey().charAt(0) - 'A' + 1;
                int to = down ? last + added : result.get("columnCount").asInt();
                int found = IntStream.rangeClosed(from, to).filter(i -> {
                    String place = down ? column(group.getKey()) + i : TemplateParser.cellName(row(group.getKey()), i);
                    return cells.containsKey(place) && Objects.equals(cells.get(place), value);
                }).findFirst().orElseThrow(() -> new AssertionError("no copy " + group));
                if (down) {
                    row = found;
                } else {
                    keyColumn = from;
                    column = found;
                }
            }
            for (Map.Entry<String, JsonNode> expected : copy.get("cells").properties()) {
                String name = expected.getKey();
                int templateColumn = name.charAt(0) - 'A' + 1;
                int templateRow = row(name);
                int resultRow = templateRow > last ? templateRow + added : templateRow < first || row == 0 ? templateRow : row;
                int resultColumn = keyColumn != 0 && templateColumn == keyColumn ? column : templateColumn;
                JsonNode cell = result.get("cells").valueStream().filter(c -> c.get("row").asInt() == resultRow
                        && c.get("column").asInt() == resultColumn).findFirst().orElseThrow();
                assertThat(conditionStyle(result, cell)).as("%s of %s", name, copy.get("at"))
                        .isEqualTo(withoutNulls(expected.getValue()));
            }
        }
    }

    /** What a condition can change, of a cell of the result. */
    static Map<String, String> conditionStyle(JsonNode result, JsonNode cell) {
        return withoutNulls(result.get("styles").get(cell.get("style").asInt()));
    }

    private static Map<String, String> withoutNulls(JsonNode style) {
        Map<String, String> effects = new TreeMap<>();
        for (String key : List.of("color", "backgroundColor", "bold")) {
            if (style.has(key) && !style.get(key).isNull()) {
                effects.put(key, style.get(key).asString());
            }
        }
        return effects;
    }

    /** Which region is the first one differs between the databases, so that any row may be it. */
    private void assertFirstRow(JsonNode firstRow) {
        int width = result.get("columnCount").asInt();
        int perCopy = (int) template.get("cells").valueStream()
                .filter(cell -> cell.path("expand").asString("").equals("RIGHT"))
                .mapToInt(cell -> cell.path("columnSpan").asInt(1)).findFirst().orElseThrow();
        assertThat(IntStream.rangeClosed(first, last + added).boxed()).anyMatch(row -> firstRow.properties().stream()
                .allMatch(entry -> {
                    List<String> expected = entry.getValue().valueStream().map(SampleExpectations::text).toList();
                    List<String> actual = new ArrayList<>();
                    for (int column = entry.getKey().charAt(0) - 'A' + 1; column <= width
                            && actual.size() < expected.size(); column += perCopy) {
                        actual.add(cells.get(TemplateParser.cellName(row, column)));
                    }
                    return actual.equals(expected);
                }));
    }

    private void assertNotices() {
        List<String> messages = messages(result);
        assertThat(messages).hasSize(expect.get("notices").size());
        for (int i = 0; i < messages.size(); i++) {
            JsonNode notice = expect.get("notices").get(i);
            Matcher matcher = NOTICE.matcher(messages.get(i));
            assertThat(matcher.matches()).as(messages.get(i)).isTrue();
            String source = template.get("sources").valueStream()
                    .filter(s -> s.get("id").asString().equals(notice.get("sourceId").asString())).findFirst().orElseThrow()
                    .get("name").asString();
            assertThat(matcher.group(1)).isEqualTo(source);
            assertThat(matcher.group(2)).isEqualTo(notice.get("groups").asString());
            assertThat(matcher.group(3)).isEqualTo(notice.get("fields").valueStream()
                    .map(field -> Map.of("city", "城市", "category", "品类", "region", "区域").get(field.asString()))
                    .collect(Collectors.joining("、")));
            if (notice.has("values")) {
                assertThat(matcher.group(4).split("、")).containsExactlyInAnyOrder(
                        notice.get("values").valueStream().map(JsonNode::asString).toArray(String[]::new));
            }
        }
    }

    // ---- results -------------------------------------------------------------------------------------

    /** Values as texts, numbers without trailing zeros, by place. */
    static Map<String, String> cells(JsonNode result) {
        Map<String, String> cells = new LinkedHashMap<>();
        result.get("cells").forEach(cell -> cells.put(name(cell), text(cell.get("value"))));
        return cells;
    }

    /** The cells, and an expanding one in all rows of its copy: also next to a subtotal, where it is not merged into. */
    private Map<String, String> covered() {
        Map<String, String> covered = new LinkedHashMap<>(cells);
        template.get("cells").valueStream().filter(cell -> cell.path("expand").asString("").equals("DOWN"))
                .map(cell -> column(name(cell))).forEach(column -> {
                    for (int row = first + 1; row <= last + added; row++) {
                        if (!cells.containsKey(column + row)) {
                            covered.put(column + row, covered.get(column + (row - 1)));
                        }
                    }
                });
        return covered;
    }

    static List<String> messages(JsonNode result) {
        return result.get("notices").valueStream().map(notice -> notice.get("message").asString()).toList();
    }

    static String text(JsonNode value) {
        return value.isNull() ? null : value.isNumber() ? text(value.decimalValue()) : value.asString();
    }

    static String text(BigDecimal value) {
        return value == null ? null : value.stripTrailingZeros().toPlainString();
    }

    private static String name(JsonNode cell) {
        return TemplateParser.cellName(cell.get("row").asInt(), cell.get("column").asInt());
    }

    private static String column(String name) {
        return name.substring(0, 1);
    }

    private static int row(String name) {
        return Integer.parseInt(name.substring(1));
    }
}
