package org.aibi.report.render;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import org.aibi.common.security.Role;
import org.aibi.common.time.ServerTimeZone;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.type.DataType;
import org.aibi.export.ExcelExporter;
import org.aibi.query.QueryService;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.request.ReportSourcesQuery;
import org.aibi.query.request.ReportTimeBudget;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.ReportRows;
import org.aibi.query.result.ValueNotUniqueDetails;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.report.ReportProperties;
import org.aibi.report.template.Axis;
import org.aibi.report.template.Parents;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTemplate.Aggregate;
import org.aibi.report.template.ReportTemplate.Bound;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.CellStyle;
import org.aibi.report.template.ReportTemplate.Content;
import org.aibi.report.template.ReportTemplate.Detail;
import org.aibi.report.template.ReportTemplate.Expand;
import org.aibi.report.template.ReportTemplate.Group;
import org.aibi.report.template.ReportTemplate.NumberFormat;
import org.aibi.report.template.ReportTemplate.NumberFormatType;
import org.aibi.report.template.ReportTemplate.Parent;
import org.aibi.report.template.ReportTemplate.Sort;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTemplate.SourceLink;
import org.aibi.report.template.ReportTemplate.Text;
import org.aibi.report.template.ReportTemplate.Value;
import org.aibi.report.template.TemplateNormalizer;
import org.aibi.report.template.TemplateValidator;
import org.junit.jupiter.api.Test;

/**
 * Random templates over three sources, two of them in one datasource, against a slow and simple calculation from the raw
 * rows (CR-008 §5.4, 架构 §2.15.10): the copies and the value of every cell, when a value is not unique, and what the notices
 * say. The queries are answered in memory as {@code QueryService} does; everything after them is the real thing.
 */
class ReportSourcesRandomTest {

    private static final int TEMPLATES = 200_000 * Integer.getInteger("report.exhaustive", 1);
    private static final QueryContext CONTEXT = QueryContext.ofReport(1, Role.ADMIN, QueryEntry.REPORT_PREVIEW, null);

    /** Columns of every dataset; the field ID is 10 × the dataset ID + this. */
    private static final int REGION = 1;
    private static final int CITY = 2;
    private static final int CHANNEL = 3;
    private static final int AMOUNT = 4;
    private static final int ID = 5;
    private static final List<Integer> TEXTS = List.of(REGION, CITY, CHANNEL);

    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Map.of(1L, dataset(1, 1), 2L, dataset(2, 1), 3L,
            dataset(3, 2));
    /** By dataset. Each has groups that others do not have, combinations too, and nulls. */
    private static final Map<Long, List<Object[]>> ROWS = Map.of(
            1L, List.of(row(1, "A", "A1", "web", "10"), row(2, "A", "A1", "web", "5.5"), row(3, "A", "A2", "shop", "7"),
                    row(4, "B", "B1", "web", null), row(5, null, "B1", "shop", "2"), row(6, null, null, null, "1")),
            2L, List.of(row(1, "A", "A1", "web", "3"), row(2, "A", "B1", "shop", "4"), row(3, "C", "C1", "web", "8"),
                    row(4, "B", null, "web", "16"), row(5, "A", "A2", null, "32")),
            3L, List.of(row(1, "C", "C1", "shop", "100"), row(2, "A", "A1", "shop", "200"),
                    row(3, "A", "A1", "web", "400"), row(4, null, "D1", "mail", "800"), row(5, "B", "B1", null, "1600")));

    private static Object[] row(long id, String region, String city, String channel, String amount) {
        return new Object[] {null, region, city, channel, amount == null ? null : new BigDecimal(amount), id};
    }

    private final QueryService queryService = mock(QueryService.class, withSettings().stubOnly());
    private final ReportRenderer renderer = new ReportRenderer(queryService, new ReportSlots(1, 1, 5),
            new ReportProperties(100_000, 1, 1), Clock.fixed(Instant.EPOCH, ZoneOffset.UTC),
            new ServerTimeZone(ZoneId.of("UTC")), mock(ExcelExporter.class));

    private int accepted;
    private int withNotices;
    private int withTwoNotices;
    private int withColumns;
    private int notUnique;
    private int notUniqueNotShown;

    @Test
    void cellsAndNoticesAreThoseOfTheRawRows() {
        when(queryService.reportTimeBudget()).thenAnswer(call -> new ReportTimeBudget(Duration.ofSeconds(30)));
        when(queryService.runReport(any(ReportSourcesQuery.class), any()))
                .thenAnswer(call -> answer((ReportSourcesQuery) call.getArgument(0)));
        Random random = new Random(590);
        for (int i = 0; i < TEMPLATES; i++) {
            ReportTemplate template = TemplateNormalizer.normalize(randomTemplate(random));
            try {
                Parents parents;
                try {
                    parents = TemplateValidator.validate(template, DATASETS);
                } catch (ApiException e) {
                    continue;
                }
                accepted++;
                check(template, parents);
            } catch (AssertionError | RuntimeException e) {
                throw new AssertionError("template " + i + ": " + e.getMessage() + "\n" + template.sources() + "\n"
                        + template.cells().stream().map(Cell::toString).collect(Collectors.joining("\n")), e);
            }
        }

        System.out.printf("ReportSourcesRandomTest: %,d accepted, %,d with notices (%,d with several, %,d along columns), "
                + "%,d values not unique, %,d only where not shown%n", accepted, withNotices, withTwoNotices, withColumns,
                notUnique, notUniqueNotShown);
        assertThat(accepted).isGreaterThan(10_000);
        assertThat(withNotices).isGreaterThan(3_000);
        assertThat(withTwoNotices).isGreaterThan(300);
        assertThat(withColumns).isGreaterThan(300);
        assertThat(notUnique).isGreaterThan(300);
        assertThat(notUniqueNotShown).isGreaterThan(100);
    }

    // ---- the templates -------------------------------------------------------------------------------

    private static ReportTemplate randomTemplate(Random random) {
        int count = 2 + random.nextInt(6);
        List<Integer> places = new ArrayList<>();
        while (places.size() < count) {
            int place = random.nextInt(16);
            if (!places.contains(place)) {
                places.add(place);
            }
        }
        places.sort(null);
        List<Cell> cells = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int dataset = 1 + random.nextInt(3);
            String source = "s" + dataset;
            int kind = random.nextInt(12);
            Expand expand = kind < 4 || kind == 6 ? Expand.DOWN : kind < 6 ? Expand.RIGHT : null;
            Content content = switch (kind) {
                case 0, 1, 2, 3, 4, 5 -> new Group(source, 10 * dataset + TEXTS.get(random.nextInt(3)), null,
                        random.nextBoolean() ? SortDirection.ASC : SortDirection.DESC);
                case 6 -> new Detail(source, 10 * dataset + ID, List.of(new Sort(10 * dataset + ID, SortDirection.ASC)));
                case 7, 8 -> new Value(source, 10 * dataset + CHANNEL);
                case 9 -> new Text("text");
                default -> new Aggregate(source, 10 * dataset + AMOUNT,
                        kind == 10 ? Aggregation.SUM : Aggregation.COUNT);
            };
            // The number format names the cell, so that its copies can be told in the result.
            cells.add(new Cell("c" + i, places.get(i) / 4 + 1, places.get(i) % 4 + 1, null, null, expand,
                    random.nextInt(5) == 0 ? new Parent(Parent.Mode.NONE, null) : Parent.AUTO,
                    random.nextInt(5) == 0 ? new Parent(Parent.Mode.NONE, null) : Parent.AUTO,
                    new CellStyle(new NumberFormat(NumberFormatType.DECIMAL, i, null), null), content));
        }
        List<Source> sources = new ArrayList<>();
        for (int dataset = 1; dataset <= 3; dataset++) {
            String source = "s" + dataset;
            List<SourceLink> links = new ArrayList<>();
            for (Cell cell : cells) {
                if (cell.content() instanceof Group group && !group.sourceId().equals(source)) {
                    // Mostly the same column.
                    links.add(new SourceLink(10 * dataset + (random.nextInt(4) > 0 ? group.fieldId() % 10
                            : TEXTS.get(random.nextInt(3))), cell.id()));
                }
            }
            sources.add(new Source(source, "n" + dataset, dataset, List.of(), links));
        }
        return new ReportTemplate(1, 4, 4, sources, cells);
    }

    // ---- the checks ----------------------------------------------------------------------------------

    /** Values of the groups by cell ID, and the raw row of a detail. */
    private record Copy(Map<String, Object> groups, Object[] detail) {
    }

    private void check(ReportTemplate template, Parents parents) {
        Map<String, List<Object>> expected = new HashMap<>();
        boolean refused = false;
        for (Cell cell : template.cells()) {
            List<Object> values = new ArrayList<>();
            for (Copy row : copies(template, parents.anchors(Axis.ROWS, cell.id()))) {
                for (Copy column : copies(template, parents.anchors(Axis.COLUMNS, cell.id()))) {
                    Map<String, Object> groups = new LinkedHashMap<>(row.groups);
                    groups.putAll(column.groups);
                    if (cell.content() instanceof Value value && row.detail == null
                            && distinct(rows(template, value.sourceId(), groups), CHANNEL).size() > 1) {
                        refused = true;
                    } else {
                        values.add(value(template, cell, groups, row.detail));
                    }
                }
            }
            expected.put(cell.id(), values);
        }
        ReportResult result;
        try {
            result = renderer.render(template, parents, List.of(), DATASETS, null, CONTEXT, false);
        } catch (ApiException e) {
            require(refused && e.details() instanceof ReportDataInvalidDetails details
                    && details.reason() == ReportDataInvalidDetails.Reason.VALUE_NOT_UNIQUE, "refused with " + e.details());
            notUnique++;
            return;
        }
        require(!refused, "a value that is not unique is shown");

        Map<String, List<Object>> actual = new HashMap<>();
        template.cells().forEach(cell -> actual.put(cell.id(), new ArrayList<>()));
        for (ReportResult.Cell cell : result.cells()) {
            actual.get("c" + result.styles().get(cell.style()).numberFormat().decimals()).add(cell.value());
        }
        expected.forEach((id, values) -> require(values.equals(actual.get(id)),
                id + " is " + actual.get(id) + " instead of " + values));
        checkNotices(template, parents, result.notices());
    }

    /** From the rows alone: a combination of a source is shown when it is among the copies along rows and columns. */
    private void checkNotices(ReportTemplate template, Parents parents, List<ReportResult.Notice> notices) {
        List<String> expected = new ArrayList<>();
        long total = 0;
        boolean columns = false;
        boolean severalValuesNotShown = false;
        for (Source source : template.sources()) {
            Set<List<Cell>> keys = new LinkedHashSet<>();
            for (Cell cell : template.cells()) {
                if (cell.content() instanceof Bound bound && bound.sourceId().equals(source.id())) {
                    keys.add(parents.anchors(cell.id()).stream().filter(anchor -> anchor.content() instanceof Group)
                            .toList());
                }
            }
            for (List<Cell> key : keys) {
                if (key.stream().allMatch(cell -> ((Group) cell.content()).sourceId().equals(source.id()))) {
                    continue;
                }
                Set<Map<String, Object>> shownRows = shown(template, parents, Axis.ROWS, key);
                Set<Map<String, Object>> shownColumns = shown(template, parents, Axis.COLUMNS, key);
                Set<Map<String, Object>> missing = new HashSet<>();
                for (Object[] row : ROWS.get(source.datasetId())) {
                    Map<String, Object> combination = new HashMap<>();
                    key.forEach(cell -> combination.put(cell.id(), row[column(template, source.id(), cell)]));
                    if (!shownRows.contains(along(key, Expand.DOWN, combination))
                            || !shownColumns.contains(along(key, Expand.RIGHT, combination))) {
                        missing.add(combination);
                    }
                }
                if (missing.stream().anyMatch(groups -> distinct(rows(template, source.id(), groups), CHANNEL).size() > 1)
                        && template.cells().stream().anyMatch(cell -> cell.content() instanceof Value value
                                && value.sourceId().equals(source.id()) && Set.copyOf(key).equals(
                                        Set.copyOf(parents.anchors(cell.id()))))) {
                    severalValuesNotShown = true;
                }
                boolean finest = keys.stream().noneMatch(other -> other.size() > key.size() && other.containsAll(key));
                if (finest && !missing.isEmpty()) {
                    total += missing.size();
                    columns |= key.stream().anyMatch(cell -> cell.expand() == Expand.RIGHT);
                    expected.add(source.name() + " " + missing.size() + " " + missing.stream().map(combination -> key.stream()
                            .map(cell -> Objects.toString(combination.get(cell.id()), "空"))
                            .collect(Collectors.joining(" / "))).sorted().toList());
                }
            }
        }
        List<String> actual = notices.stream().map(notice -> {
            require(notice.code().equals("UNMATCHED_GROUPS"), notice.toString());
            String[] parts = notice.message().split("来源“|”有 | 组“|”在表里没有对应的行：|。合计格");
            return parts[1] + " " + parts[2] + " " + Arrays.stream(parts[4].split("、")).sorted().toList();
        }).toList();
        // The order is that of the sources; two blocks of a source: ReportNoticesTest.
        require(expected.stream().sorted().toList().equals(actual.stream().sorted().toList()),
                "notices " + actual + " instead of " + expected);
        require(actual.stream().map(text -> text.substring(0, 2)).toList()
                .equals(actual.stream().map(text -> text.substring(0, 2)).sorted().toList()), "order of " + actual);
        List<ReportResult.Notice> generic = renderer.render(template, parents, List.of(), DATASETS, null, CONTEXT, true).notices();
        require(generic.equals(total == 0 ? List.of() : List.of(new ReportResult.Notice("UNMATCHED_GROUPS", "有 " + total
                + " 组数据在表里没有对应的行。合计格包含它们，按行相加的公式不包含。"))), "generic " + generic);

        withNotices += actual.isEmpty() ? 0 : 1;
        withTwoNotices += actual.size() > 1 ? 1 : 0;
        withColumns += columns ? 1 : 0;
        notUniqueNotShown += severalValuesNotShown ? 1 : 0;
    }

    private static Set<Map<String, Object>> shown(ReportTemplate template, Parents parents, Axis axis, List<Cell> key) {
        List<Cell> along = key.stream().filter(axis::expands).toList();
        if (along.isEmpty()) {
            return Set.of(Map.of());
        }
        return copies(template, parents.anchors(axis, along.getLast().id())).stream().map(Copy::groups)
                .collect(Collectors.toSet());
    }

    private static Map<String, Object> along(List<Cell> key, Expand expand, Map<String, Object> combination) {
        Map<String, Object> along = new HashMap<>();
        key.stream().filter(cell -> cell.expand() == expand)
                .forEach(cell -> along.put(cell.id(), combination.get(cell.id())));
        return along;
    }

    /** One after the other: each value of an anchor that its source has with the values of those before it. */
    private static List<Copy> copies(ReportTemplate template, List<Cell> anchors) {
        List<Copy> copies = List.of(new Copy(Map.of(), null));
        for (Cell anchor : anchors) {
            List<Copy> next = new ArrayList<>();
            for (Copy copy : copies) {
                List<Object[]> rows = rows(template, ((Bound) anchor.content()).sourceId(), copy.groups);
                if (anchor.content() instanceof Group group) {
                    Comparator<Object> order = Comparator.nullsLast(group.direction() == SortDirection.ASC
                            ? Comparator.comparing(String.class::cast) : Comparator.comparing(String.class::cast).reversed());
                    distinct(rows, (int) (group.fieldId() % 10)).stream().sorted(order).forEach(value -> {
                        Map<String, Object> groups = new LinkedHashMap<>(copy.groups);
                        groups.put(anchor.id(), value);
                        next.add(new Copy(groups, null));
                    });
                } else {
                    rows.forEach(row -> next.add(new Copy(copy.groups, row)));
                }
            }
            copies = next;
        }
        return copies;
    }

    private static Object value(ReportTemplate template, Cell cell, Map<String, Object> groups, Object[] detail) {
        return switch (cell.content()) {
            case Text text -> text.text();
            case Group ignored -> groups.get(cell.id());
            case Detail ignored -> ReportResult.roundValue(detail[ID]);
            case Value value -> detail != null ? detail[CHANNEL]
                    : rows(template, value.sourceId(), groups).stream().map(row -> row[CHANNEL])
                            .filter(Objects::nonNull).findFirst().orElse(null);
            case Aggregate aggregate -> ReportResult.roundValue(aggregate(aggregate.aggregation(), AMOUNT,
                    rows(template, aggregate.sourceId(), groups)));
            case ReportTemplate.Formula ignored -> throw new UnsupportedOperationException();
        };
    }

    /** The rows of a source with these values, compared in Java, which is what both kinds of matching have to come to. */
    private static List<Object[]> rows(ReportTemplate template, String sourceId, Map<String, Object> groups) {
        Source source = source(template, sourceId);
        Map<String, Cell> cells = template.cells().stream().collect(Collectors.toMap(Cell::id, cell -> cell));
        return ROWS.get(source.datasetId()).stream().filter(row -> groups.entrySet().stream().allMatch(group ->
                Objects.equals(row[column(template, sourceId, cells.get(group.getKey()))], group.getValue()))).toList();
    }

    /** The column of the source for a group: of its own, or the linked one. */
    private static int column(ReportTemplate template, String sourceId, Cell cell) {
        Group group = (Group) cell.content();
        return (int) ((group.sourceId().equals(sourceId) ? group.fieldId()
                : source(template, sourceId).linkTo(cell.id()).fieldId()) % 10);
    }

    private static Source source(ReportTemplate template, String id) {
        return template.sources().stream().filter(source -> source.id().equals(id)).findFirst().orElseThrow();
    }

    private static Set<Object> distinct(List<Object[]> rows, int column) {
        Set<Object> values = new LinkedHashSet<>();
        rows.forEach(row -> values.add(row[column]));
        return values;
    }

    private static Object aggregate(Aggregation aggregation, int column, List<Object[]> rows) {
        List<BigDecimal> values = rows.stream().map(row -> (BigDecimal) row[column]).filter(Objects::nonNull).toList();
        return aggregation == Aggregation.COUNT ? (Object) (long) values.size()
                : values.stream().reduce(BigDecimal::add).orElse(null);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    // ---- QueryService in memory ----------------------------------------------------------------------

    private static Map<String, ReportRows> answer(ReportSourcesQuery query) {
        Map<String, ReportRows> answer = new LinkedHashMap<>();
        query.sources().forEach(source -> answer.put(source.key(), answer(source.query())));
        for (ReportSourcesQuery.Alignment alignment : query.alignments()) {
            Object[] owned = answer.get(alignment.ownerKey()).groupValues().get(alignment.groupKey());
            for (String linked : alignment.linkedKeys()) {
                answer.computeIfPresent(linked, (key, rows) -> rows.renumbered(alignment.groupKey(),
                        Arrays.stream(rows.groupValues().get(alignment.groupKey()))
                                .mapToInt(value -> Arrays.asList(owned).indexOf(value) + 1).toArray(), owned));
            }
        }
        return answer;
    }

    private static ReportRows answer(ReportQuery query) {
        List<Object[]> all = ROWS.get(query.datasetId());
        Map<String, Integer> columns = new HashMap<>();
        Map<String, Object[]> values = new HashMap<>();
        for (ReportQuery.Group group : query.groups()) {
            int column = (int) (group.fieldId() % 10);
            columns.put(group.key(), column);
            Comparator<Object> order = Comparator.comparing(String.class::cast);
            values.put(group.key(), distinct(all, column).stream().sorted(Comparator.nullsLast(
                    group.direction() == SortDirection.ASC ? order : order.reversed())).toArray());
        }
        List<ReportRows.LevelRows> levels = new ArrayList<>();
        for (ReportQuery.Level level : query.levels()) {
            Map<int[], List<Object[]>> byNumbers = new TreeMap<>(Arrays::compare);
            for (Object[] row : all) {
                byNumbers.computeIfAbsent(level.groupKeys().stream().mapToInt(key -> 1 + Arrays.asList(values.get(key))
                        .indexOf(row[columns.get(key)])).toArray(), ignored -> new ArrayList<>()).add(row);
            }
            List<ReportRows.Row> rows = new ArrayList<>();
            byNumbers.forEach((numbers, group) -> {
                switch (level) {
                    case ReportQuery.Aggregates aggregates -> rows.add(new ReportRows.Row(numbers, aggregates.measures()
                            .stream().map(m -> aggregate(m.aggregation(), (int) (m.fieldId() % 10), group)).toArray()));
                    case ReportQuery.Detail detail -> group.forEach(row -> rows.add(new ReportRows.Row(numbers,
                            detail.columns().stream().map(c -> row[(int) (c.fieldId() % 10)]).toArray())));
                    case ReportQuery.UniqueValue value -> {
                        Set<Object> distinct = distinct(group, (int) (value.fieldId() % 10));
                        if (distinct.size() > 1 && !value.markNotUnique()) {
                            throw new ApiException(ErrorCode.REPORT_DATA_INVALID, null,
                                    new ValueNotUniqueDetails(value.key()));
                        }
                        rows.add(distinct.size() > 1 ? new ReportRows.Row(numbers, new Object[0], true)
                                : new ReportRows.Row(numbers, distinct.toArray()));
                    }
                }
            });
            levels.add(new ReportRows.LevelRows(level.groupKeys(), rows));
        }
        return new ReportRows(levels, values);
    }

    private static DatasetLookup.Dataset dataset(long id, long datasource) {
        return new DatasetLookup.Dataset(id, datasource, DatasetKind.TABLE, "sample", "t" + id, null, List.of(
                field(id, REGION, DataType.STRING), field(id, CITY, DataType.STRING), field(id, CHANNEL, DataType.STRING),
                field(id, AMOUNT, DataType.DECIMAL), field(id, ID, DataType.INTEGER)));
    }

    private static DatasetLookup.Field field(long dataset, int column, DataType type) {
        return new DatasetLookup.Field(10 * dataset + column, "f" + column, column, type, false, "f" + column,
                type.isNumeric() ? FieldRole.MEASURE : FieldRole.DIMENSION, null, false);
    }
}
