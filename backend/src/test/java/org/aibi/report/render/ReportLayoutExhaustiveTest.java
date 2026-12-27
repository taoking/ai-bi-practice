package org.aibi.report.render;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.TreeMap;

import org.aibi.common.error.ApiException;
import org.aibi.common.type.DataType;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.ReportRows;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.report.render.QueryPlan.SourcePlan;
import org.aibi.report.template.Axis;
import org.aibi.report.template.Parents;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTemplate.Aggregate;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.CellStyle;
import org.aibi.report.template.ReportTemplate.Content;
import org.aibi.report.template.ReportTemplate.Detail;
import org.aibi.report.template.ReportTemplate.Expand;
import org.aibi.report.template.ReportTemplate.Group;
import org.aibi.report.template.ReportTemplate.NumberFormat;
import org.aibi.report.template.ReportTemplate.NumberFormatType;
import org.aibi.report.template.ReportTemplate.Parent;
import org.aibi.report.template.ReportTemplate.Parent.Mode;
import org.aibi.report.template.ReportTemplate.Sort;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTemplate.Text;
import org.aibi.report.template.ReportTemplate.Value;
import org.aibi.report.template.TemplateNormalizer;
import org.aibi.report.template.TemplateValidator;
import org.junit.jupiter.api.Test;

/**
 * Exhaustive layout verification required by CR-008 §3.4 and 架构 §2.15.5, in both directions and with merged cells.
 *
 * <p>For every template {@link TemplateValidator} accepts, runs the real {@link QueryPlan} and {@link ReportLayout}
 * against raw rows in memory (some with nulls and missing combinations, and none at all) and checks, from the raw rows
 * and the anchors alone:
 * <ol>
 *   <li>no two cells overlap, all are in the grid and in order;</li>
 *   <li>a cell has as many copies as its anchors have combinations of values: those along the rows times those along the
 *       columns, in rows and columns of their own and in order;</li>
 *   <li>the value of every copy;</li>
 *   <li>the copies of a block follow each other without mixing, and a merged cell goes around all that is in it;</li>
 *   <li>what is in the lines of a block without repeating with it is in the first copy of the nearest one.</li>
 * </ol>
 *
 * <p>With {@code -Dreport.exhaustive=<n>}, {@code n} > 1, three merged cells are enumerated completely and {@code n} times
 * as many random templates are drawn. The build takes a sample, always the same one.
 */
class ReportLayoutExhaustiveTest {

    private static final int FACTOR = Integer.getInteger("report.exhaustive", 1);
    private static final Instant NOW = Instant.parse("2026-12-25T00:00:00Z");
    private static final Parent NONE = new Parent(Mode.NONE, null);

    private static final long F_REGION = 1L;
    private static final long F_CITY = 2L;
    private static final long F_ORDER_ID = 3L;
    private static final long F_TAG = 4L;      // the same in all rows, so VALUE never fails VALUE_NOT_UNIQUE
    private static final long F_AMOUNT = 5L;
    private static final long F_QUARTER = 6L;
    private static final long F_CHANNEL = 7L;
    /** Of the first, second, ... group in each direction. */
    private static final List<Long> DOWN_FIELDS = List.of(F_REGION, F_CITY, F_QUARTER);
    private static final List<Long> RIGHT_FIELDS = List.of(F_QUARTER, F_CHANNEL, F_REGION);

    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Map.of(1L, new DatasetLookup.Dataset(
            1L, 1L, DatasetKind.TABLE, "sample", "mem", null, List.of(
                    field(F_REGION, "region", DataType.STRING),
                    field(F_CITY, "city", DataType.STRING),
                    field(F_ORDER_ID, "order_id", DataType.INTEGER),
                    field(F_TAG, "tag", DataType.STRING),
                    field(F_AMOUNT, "amount", DataType.DECIMAL),
                    field(F_QUARTER, "quarter", DataType.STRING),
                    field(F_CHANNEL, "channel", DataType.STRING))));
    private static final List<Source> SOURCES = List.of(new Source("s1", "mem", 1L, List.of()));

    /** Groups of different sizes, missing combinations, nulls, and a decimal to be rounded to 8 places. */
    private static final List<Map<Long, Object>> RAW_ROWS = List.of(
            row("A", "A1", 101L, "Q1", "web", "10.123456789"),
            row("A", "A1", 102L, "Q2", "web", "20.00"),
            row("A", "A2", 103L, "Q1", "shop", null),
            row("B", "B1", 104L, "Q3", "shop", "5.50"),
            row(null, "N1", 105L, "Q2", null, "7.25"),
            row(null, null, 106L, null, "web", "0.000000004"));

    private static Map<Long, Object> row(String region, String city, long orderId, String quarter, String channel,
            String amount) {
        Map<Long, Object> row = new HashMap<>();
        row.put(F_REGION, region);
        row.put(F_CITY, city);
        row.put(F_ORDER_ID, orderId);
        row.put(F_TAG, "T");
        row.put(F_AMOUNT, amount == null ? null : new BigDecimal(amount));
        row.put(F_QUARTER, quarter);
        row.put(F_CHANNEL, channel);
        return row;
    }

    private enum Kind {
        GROUP_DOWN(Expand.DOWN), GROUP_RIGHT(Expand.RIGHT), DETAIL(Expand.DOWN), VALUE(null), AGGREGATE(null), TEXT(null);

        final Expand expand;

        Kind(Expand expand) {
            this.expand = expand;
        }
    }

    private record Place(int row, int column, int rows, int columns) {

        boolean overlaps(Place other) {
            return row < other.row + other.rows && other.row < row + rows && column < other.column + other.columns
                    && other.column < column + columns;
        }
    }

    // ---- the templates -----------------------------------------------------------------------------

    @Test
    void oneAndTwoCellsWithEveryMerge() {
        Stats stats = new Stats();
        enumerate(1, places(true), 1, stats);
        enumerate(2, places(true), 1, stats);

        stats.assertAccepted(20_000);
    }

    @Test
    void threeCellsWithoutMerges() {
        Stats stats = new Stats();
        enumerate(3, places(false), 1, stats);

        stats.assertAccepted(20_000);
    }

    @Test
    void threeCellsWithEveryMerge() {
        Stats stats = new Stats();
        enumerate(3, places(true), FACTOR > 1 ? 1 : 10, stats);

        stats.assertAccepted(20_000);
    }

    @Test
    void randomTemplatesOfFourToEightCells() {
        Random random = new Random(563);
        Stats stats = new Stats();
        for (int i = 0; i < 400_000 * FACTOR; i++) {
            check(5, 5, randomCells(random), stats);
        }

        stats.assertAccepted(10_000);
    }

    /**
     * Two groups inside each other in both directions, and every one or two cells where their rows and columns meet: what
     * is merged automatically both ways. Too rare in templates that are drawn.
     */
    @Test
    void cellsWhereNestedBlocksOfBothDirectionsMeet() {
        List<Place> expanders = List.of(new Place(1, 3, 1, 3), new Place(2, 1, 3, 1), new Place(2, 2, 3, 1),
                new Place(5, 3, 1, 3));
        List<List<Place>> placements = new ArrayList<>();
        List<Place> inside = places(true).stream()
                .map(place -> new Place(place.row + 1, place.column + 2, place.rows, place.columns)).toList();
        choosePlaces(1, inside, 0, new ArrayList<>(), placements);
        choosePlaces(2, inside, 0, new ArrayList<>(), placements);
        Stats stats = new Stats();
        for (List<Place> chosen : placements) {
            // For each: text or aggregate, with the outer, the inner or no parent on the left and above.
            for (int code = 0; code < Math.pow(18, chosen.size()); code++) {
                List<Place> all = new ArrayList<>(expanders);
                all.addAll(chosen);
                Kind[] kinds = Arrays.copyOf(new Kind[] {Kind.GROUP_RIGHT, Kind.GROUP_DOWN, Kind.GROUP_DOWN,
                        Kind.GROUP_RIGHT}, all.size());
                Parent[] left = Arrays.copyOf(new Parent[] {NONE, NONE, child(1), NONE}, all.size());
                Parent[] up = Arrays.copyOf(new Parent[] {NONE, NONE, NONE, child(0)}, all.size());
                for (int i = 4, rest = code; i < all.size(); i++, rest /= 18) {
                    kinds[i] = rest % 2 == 0 ? Kind.TEXT : Kind.AGGREGATE;
                    left[i] = List.of(NONE, child(1), child(2)).get(rest / 2 % 3);
                    up[i] = List.of(NONE, child(0), child(3)).get(rest / 6 % 3);
                }
                check(5, 5, cells(all, kinds, left, up), stats);
            }
        }

        stats.assertAccepted(5_000);
    }

    /**
     * Two blocks next to each other, the second one with a group inside so that the first copies differ in size, and every
     * one or two cells before, between and after them that belong to neither. In both directions.
     */
    @Test
    void cellsNextToTwoBlocksWithoutBeingOfThem() {
        List<Place> blocks = List.of(new Place(1, 2, 1, 1), new Place(2, 2, 1, 1), new Place(3, 2, 1, 1),
                new Place(1, 4, 1, 1), new Place(2, 4, 1, 1), new Place(3, 4, 1, 1), new Place(1, 5, 1, 1));
        Parent[] parents = {NONE, child(0), child(0), NONE, child(3), child(3), child(3)};
        List<Place> beside = places(true).stream().filter(place -> place.columns == 1)
                .map(place -> new Place(place.row, List.of(1, 3, 6).get(place.column - 1), place.rows, 1)).toList();
        List<List<Place>> placements = new ArrayList<>();
        choosePlaces(1, beside, 0, new ArrayList<>(), placements);
        choosePlaces(2, beside, 0, new ArrayList<>(), placements);
        Stats stats = new Stats();
        for (List<Place> chosen : placements) {
            for (int code = 0; code < 1 << chosen.size(); code++) {
                List<Place> all = new ArrayList<>(blocks);
                all.addAll(chosen);
                Parent[] own = Arrays.copyOf(parents, all.size());
                Parent[] none = new Parent[all.size()];
                Arrays.fill(none, NONE);
                Arrays.fill(own, blocks.size(), own.length, NONE);
                for (Kind group : List.of(Kind.GROUP_DOWN, Kind.GROUP_RIGHT)) {
                    Kind[] kinds = new Kind[all.size()];
                    Arrays.fill(kinds, Kind.TEXT);
                    kinds[0] = kinds[3] = kinds[6] = group;
                    for (int i = 0; i < chosen.size(); i++) {
                        kinds[blocks.size() + i] = (code >> i & 1) == 0 ? Kind.TEXT : Kind.AGGREGATE;
                    }
                    if (group == Kind.GROUP_DOWN) {
                        check(3, 6, cells(all, kinds, own, none), stats);
                    } else {
                        check(6, 3, cells(all.stream().map(place -> new Place(place.column, place.row, place.columns,
                                place.rows)).toList(), kinds, none, own), stats);
                    }
                }
            }
        }

        stats.assertAccepted(300);
    }

    private static Parent child(int parent) {
        return new Parent(Mode.CELL, "c" + parent);
    }

    /** Every place on 3 × 3, in template order. */
    private static List<Place> places(boolean merged) {
        List<Place> places = new ArrayList<>();
        for (int row = 1; row <= 3; row++) {
            for (int column = 1; column <= 3; column++) {
                for (int rows = 1; rows <= (merged ? 4 - row : 1); rows++) {
                    for (int columns = 1; columns <= (merged ? 4 - column : 1); columns++) {
                        places.add(new Place(row, column, rows, columns));
                    }
                }
            }
        }
        return places;
    }

    /**
     * Every kind and every parent that expands the right way, set by hand, and every template with default parents only.
     * Other parents, and those of the wrong direction, are refused (TemplateValidatorExhaustiveTest).
     *
     * @param oneOf check one of so many templates, drawn at random
     */
    private static void enumerate(int count, List<Place> places, int oneOf, Stats stats) {
        Random random = new Random(563);
        List<List<Place>> placements = new ArrayList<>();
        choosePlaces(count, places, 0, new ArrayList<>(), placements);
        int kindCombinations = (int) Math.pow(Kind.values().length, count);
        for (List<Place> chosen : placements) {
            for (int code = 0; code < kindCombinations; code++) {
                Kind[] kinds = new Kind[count];
                for (int i = 0, rest = code; i < count; i++, rest /= Kind.values().length) {
                    kinds[i] = Kind.values()[rest % Kind.values().length];
                }
                if (oneOf == 1 || random.nextInt(oneOf) == 0) {
                    Parent[] auto = new Parent[count];
                    Arrays.fill(auto, Parent.AUTO);
                    check(3, 3, cells(chosen, kinds, auto, auto), stats);
                }
                List<Parent[]> lefts = manualParents(kinds, Expand.DOWN);
                List<Parent[]> ups = manualParents(kinds, Expand.RIGHT);
                for (Parent[] left : lefts) {
                    for (Parent[] up : ups) {
                        if (oneOf == 1 || random.nextInt(oneOf) == 0) {
                            check(3, 3, cells(chosen, kinds, left, up), stats);
                        }
                    }
                }
            }
        }
    }

    private static void choosePlaces(int count, List<Place> places, int from, List<Place> chosen,
            List<List<Place>> placements) {
        if (chosen.size() == count) {
            placements.add(List.copyOf(chosen));
            return;
        }
        for (int i = from; i < places.size(); i++) {
            Place place = places.get(i);
            if (chosen.stream().noneMatch(place::overlaps)) {
                chosen.add(place);
                choosePlaces(count, places, i + 1, chosen, placements);
                chosen.removeLast();
            }
        }
    }

    /** Along one axis, for all cells: none or any other cell expanding that way; none for cells expanding across. */
    private static List<Parent[]> manualParents(Kind[] kinds, Expand expand) {
        List<Parent[]> result = List.<Parent[]>of(new Parent[kinds.length]);
        for (int i = 0; i < kinds.length; i++) {
            List<Parent> options = new ArrayList<>(List.of(NONE));
            for (int j = 0; j < kinds.length && (kinds[i].expand == null || kinds[i].expand == expand); j++) {
                if (j != i && kinds[j].expand == expand) {
                    options.add(new Parent(Mode.CELL, "c" + j));
                }
            }
            List<Parent[]> extended = new ArrayList<>();
            for (Parent[] parents : result) {
                for (Parent option : options) {
                    Parent[] copy = parents.clone();
                    copy[i] = option;
                    extended.add(copy);
                }
            }
            result = extended;
        }
        return result;
    }

    private static List<Cell> randomCells(Random random) {
        List<Place> places = new ArrayList<>();
        int wanted = 4 + random.nextInt(5);
        for (int tries = 0; places.size() < wanted && tries < 40; tries++) {
            int row = 1 + random.nextInt(5);
            int column = 1 + random.nextInt(5);
            Place place = new Place(row, column, random.nextInt(4) == 0 ? 1 + random.nextInt(6 - row) : 1,
                    random.nextInt(4) == 0 ? 1 + random.nextInt(6 - column) : 1);
            if (places.stream().noneMatch(place::overlaps)) {
                places.add(place);
            }
        }
        places.sort(Comparator.comparingInt(Place::row).thenComparingInt(Place::column));
        Kind[] kinds = new Kind[places.size()];
        Arrays.setAll(kinds, i -> Kind.values()[random.nextInt(Kind.values().length)]);
        Parent[][] parents = new Parent[2][kinds.length];
        for (int i = 0; i < kinds.length; i++) {
            for (Expand expand : Expand.values()) {
                int parent = random.nextInt(kinds.length);
                boolean usable = parent != i && kinds[parent].expand == expand
                        && (kinds[i].expand == null || kinds[i].expand == expand);
                parents[expand.ordinal()][i] = usable ? new Parent(Mode.CELL, "c" + parent)
                        : random.nextInt(4) == 0 ? NONE : Parent.AUTO;
            }
        }
        return cells(places, kinds, parents[Expand.DOWN.ordinal()], parents[Expand.RIGHT.ordinal()]);
    }

    /** The number format names the cell, so that its copies can be told in the result. */
    private static List<Cell> cells(List<Place> places, Kind[] kinds, Parent[] left, Parent[] up) {
        List<Cell> cells = new ArrayList<>(kinds.length);
        int down = 0;
        int right = 0;
        for (int i = 0; i < kinds.length; i++) {
            Content content = switch (kinds[i]) {
                case GROUP_DOWN -> new Group("s1", DOWN_FIELDS.get(down++ % 3), null, SortDirection.ASC);
                case GROUP_RIGHT -> new Group("s1", RIGHT_FIELDS.get(right++ % 3), null, SortDirection.ASC);
                case DETAIL -> new Detail("s1", F_ORDER_ID, List.of(new Sort(F_ORDER_ID, SortDirection.ASC)));
                case VALUE -> new Value("s1", F_TAG);
                case AGGREGATE -> new Aggregate("s1", F_AMOUNT, i % 2 == 0 ? Aggregation.SUM : Aggregation.COUNT);
                case TEXT -> new Text("text " + i);
            };
            Place place = places.get(i);
            cells.add(new Cell("c" + i, place.row, place.column, place.rows, place.columns, kinds[i].expand, left[i],
                    up[i], new CellStyle(new NumberFormat(NumberFormatType.DECIMAL, i, null), null), content));
        }
        return cells;
    }

    // ---- the checks --------------------------------------------------------------------------------

    private static void check(int rowCount, int columnCount, List<Cell> cells, Stats stats) {
        stats.total++;
        ReportTemplate template = TemplateNormalizer.normalize(
                new ReportTemplate(1, rowCount, columnCount, SOURCES, cells));
        Parents parents;
        try {
            parents = TemplateValidator.validate(template, DATASETS);
        } catch (ApiException e) {
            return;
        }
        stats.accepted++;
        QueryPlan plan = QueryPlan.of(template, parents, DATASETS);
        for (List<Map<Long, Object>> rawRows : List.of(RAW_ROWS, List.<Map<Long, Object>>of())) {
            try {
                verify(template, parents, ReportLayout.layout(template, parents, List.of(), plan, evaluate(plan, rawRows), DATASETS,
                        Map.of(), 100_000, false, NOW), rawRows);
            } catch (AssertionError | RuntimeException e) {
                throw new AssertionError(e.getMessage() + " (" + rawRows.size() + " rows) in " + template.cells(), e);
            }
        }
    }

    /** The raw rows of one combination of anchor values, in the order of the copies. */
    private record Copy(List<Object> key, List<Map<Long, Object>> rows) {
    }

    private static void verify(ReportTemplate template, Parents parents, ReportResult result,
            List<Map<Long, Object>> rawRows) {
        List<List<ReportResult.Cell>> copiesByCell = new ArrayList<>();
        template.cells().forEach(cell -> copiesByCell.add(new ArrayList<>()));
        boolean[][] taken = new boolean[result.rowCount() + 1][result.columnCount() + 1];
        ReportResult.Cell previous = null;
        for (ReportResult.Cell cell : result.cells()) {
            require(previous == null || previous.row() < cell.row()
                    || previous.row() == cell.row() && previous.column() < cell.column(), "order at " + cell);
            previous = cell;
            require(last(Axis.ROWS, cell) <= result.rowCount() && last(Axis.COLUMNS, cell) <= result.columnCount(),
                    "outside: " + cell);
            for (int row = cell.row(); row <= last(Axis.ROWS, cell); row++) {
                for (int column = cell.column(); column <= last(Axis.COLUMNS, cell); column++) {
                    require(!taken[row][column], "overlap at " + row + ":" + column);
                    taken[row][column] = true;
                }
            }
            copiesByCell.get(result.styles().get(cell.style()).numberFormat().decimals()).add(cell);
        }

        Map<Axis, List<Map<List<Object>, int[]>>> linesByAxis = new HashMap<>();
        for (Axis axis : Axis.values()) {
            linesByAxis.put(axis, new ArrayList<>(Collections.nCopies(template.cells().size(), null)));
        }
        for (Cell cell : template.cells()) {
            List<ReportResult.Cell> copies = copiesByCell.get(index(cell));
            List<Copy> rows = copies(parents.anchors(Axis.ROWS, cell.id()), rawRows);
            List<Copy> columns = copies(parents.anchors(Axis.COLUMNS, cell.id()), rawRows);
            require(copies.size() == rows.size() * columns.size(), cell.id() + " has " + copies.size()
                    + " copies instead of " + rows.size() + " × " + columns.size());
            for (int i = 0; i < copies.size(); i++) {
                ReportResult.Cell copy = copies.get(i);
                Copy row = rows.get(i / columns.size());
                Copy column = columns.get(i % columns.size());
                // All copies of one row copy are in the same rows, and the same for columns.
                ReportResult.Cell first = copies.get(i / columns.size() * columns.size());
                ReportResult.Cell top = copies.get(i % columns.size());
                require(copy.row() == first.row() && last(Axis.ROWS, copy) == last(Axis.ROWS, first)
                        && copy.column() == top.column() && last(Axis.COLUMNS, copy) == last(Axis.COLUMNS, top),
                        cell.id() + " is not in line");
                Object expected = expectedValue(cell, row, column);
                require(Objects.equals(copy.value(), expected), cell.id() + " copy " + i + " is " + copy.value()
                        + " instead of " + expected);
            }
            linesByAxis.get(Axis.ROWS).set(index(cell), lines(Axis.ROWS, rows, copies, columns.size()));
            linesByAxis.get(Axis.COLUMNS).set(index(cell), lines(Axis.COLUMNS, columns, copies, 1));
        }
        for (Axis axis : Axis.values()) {
            verifyLines(axis, template, parents, linesByAxis.get(axis));
            verifyNearestBlock(axis, template, parents, linesByAxis.get(axis));
        }
    }

    /** First and last result line of every copy along one axis, by the values of the anchors; empty without copies. */
    private static Map<List<Object>, int[]> lines(Axis axis, List<Copy> keys, List<ReportResult.Cell> copies, int step) {
        Map<List<Object>, int[]> lines = new LinkedHashMap<>();
        for (int i = 0; i < keys.size() && !copies.isEmpty(); i++) {
            ReportResult.Cell copy = copies.get(i * step);
            lines.put(keys.get(i).key(), new int[] {axis == Axis.ROWS ? copy.row() : copy.column(), last(axis, copy)});
        }
        return lines;
    }

    private static void verifyLines(Axis axis, ReportTemplate template, Parents parents,
            List<Map<List<Object>, int[]>> linesByCell) {
        // The copies of a block: one after the other, all of its cells together.
        for (Parents.Block block : parents.blocks(axis)) {
            int depth = parents.anchors(axis, block.expander().id()).size();
            Map<List<Object>, int[]> bands = new LinkedHashMap<>();
            linesByCell.get(index(block.expander())).keySet().forEach(
                    key -> bands.put(key, new int[] {Integer.MAX_VALUE, 0}));
            for (Cell cell : template.cells()) {
                if (parents.anchors(axis, cell.id()).contains(block.expander())) {
                    linesByCell.get(index(cell)).forEach((key, lines) -> {
                        int[] band = bands.get(key.subList(0, depth));
                        if (band != null) {
                            band[0] = Math.min(band[0], lines[0]);
                            band[1] = Math.max(band[1], lines[1]);
                        }
                    });
                }
            }
            int end = 0;
            for (int[] band : bands.values()) {
                require(band[0] > end, "copies of the block of " + block.expander().id() + " are mixed along " + axis);
                end = band[1];
            }
        }
        // A merged cell: around the copies of every block it contains, and of every cell of its own scope.
        for (Cell merged : template.cells()) {
            List<Cell> anchors = parents.anchors(axis, merged.id());
            if (!merged.manuallyMerged() || parents.blocks(axis).stream().anyMatch(block ->
                    !anchors.contains(block.expander()) && block.contains(axis.first(merged), axis.last(merged))
                            && !block.isWithin(axis.first(merged), axis.last(merged)))) {
                continue;
            }
            for (Cell cell : template.cells()) {
                List<Cell> inner = parents.anchors(axis, cell.id());
                boolean below = inner.size() >= anchors.size() && inner.subList(0, anchors.size()).equals(anchors);
                Parents.Block block = below && inner.size() > anchors.size()
                        ? parents.block(axis, inner.get(anchors.size()).id()) : null;
                int first = block == null ? axis.first(cell) : block.first();
                int last = block == null ? axis.last(cell) : block.last();
                if (!below || first < axis.first(merged) || last > axis.last(merged)) {
                    continue;
                }
                linesByCell.get(index(cell)).forEach((key, lines) -> {
                    int[] around = linesByCell.get(index(merged)).get(key.subList(0, anchors.size()));
                    require(around == null || around[0] <= lines[0] && around[1] >= lines[1],
                            merged.id() + " does not go around " + cell.id() + " along " + axis);
                });
            }
        }
    }

    /**
     * A cell that is never merged automatically, in the lines of a block without being of it: it starts on the same line as
     * the cells of the block it ends up in that are on the same template line, in their first copy.
     */
    private static void verifyNearestBlock(Axis axis, ReportTemplate template, Parents parents,
            List<Map<List<Object>, int[]>> linesByCell) {
        for (Cell cell : template.cells()) {
            List<Cell> anchors = parents.anchors(axis, cell.id());
            if (!cell.manuallyMerged() && !anchors.isEmpty()) {
                continue;
            }
            List<Cell> home = anchors;
            for (Cell next = nearestBlockAround(axis, parents, cell, home); next != null;
                    next = nearestBlockAround(axis, parents, cell, home)) {
                home = parents.anchors(axis, next.id());
            }
            if (home.size() == anchors.size()) {
                continue;
            }
            for (Cell other : template.cells()) {
                if (axis.first(other) != axis.first(cell) || !parents.anchors(axis, other.id()).equals(home)
                        || hasBlockAt(axis, parents, home, axis.first(other))) {
                    continue;
                }
                linesByCell.get(index(cell)).forEach((key, lines) -> {
                    int first = linesByCell.get(index(other)).entrySet().stream()
                            .filter(entry -> entry.getKey().subList(0, key.size()).equals(key))
                            .mapToInt(entry -> entry.getValue()[0]).min().orElse(lines[0]);
                    require(lines[0] == first, cell.id() + " is not in line with the first copy of " + other.id()
                            + " along " + axis);
                });
            }
        }
    }

    /** Of the blocks right below {@code anchors}: the last one before the cell across the axis, or the first after it. */
    private static Cell nearestBlockAround(Axis axis, Parents parents, Cell cell, List<Cell> anchors) {
        Cell before = null;
        Cell after = null;
        for (Parents.Block block : parents.blocks(axis)) {
            boolean whole = block.first() == axis.first(cell) && block.last() == axis.last(cell);
            if (!isRightBelow(axis, parents, block, anchors) || !block.contains(axis.first(cell), axis.last(cell))
                    || whole && cell.manuallyMerged()) {
                continue;
            }
            Cell expander = block.expander();
            int place = axis.other().first(expander);
            if (place < axis.other().first(cell)) {
                before = before == null || place > axis.other().first(before) ? expander : before;
            } else {
                after = after == null || place < axis.other().first(after) ? expander : after;
            }
        }
        return before == null ? after : before;
    }

    private static boolean hasBlockAt(Axis axis, Parents parents, List<Cell> anchors, int line) {
        return parents.blocks(axis).stream()
                .anyMatch(block -> isRightBelow(axis, parents, block, anchors) && block.contains(line, line));
    }

    private static boolean isRightBelow(Axis axis, Parents parents, Parents.Block block, List<Cell> anchors) {
        List<Cell> ofBlock = parents.anchors(axis, block.expander().id());
        return ofBlock.subList(0, ofBlock.size() - 1).equals(anchors);
    }

    /** In the order the template was made, not in that of the normal form. */
    private static int index(Cell cell) {
        return cell.style().numberFormat().decimals();
    }

    private static int last(Axis axis, ReportResult.Cell cell) {
        Integer span = axis == Axis.ROWS ? cell.rowSpan() : cell.columnSpan();
        return (axis == Axis.ROWS ? cell.row() : cell.column()) + (span == null ? 0 : span - 1);
    }

    /** Faster than an assertion with a description built for each of millions of checks. */
    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /** One for every combination of anchor values in the raw rows, ascending with nulls last; one without anchors. */
    private static List<Copy> copies(List<Cell> anchors, List<Map<Long, Object>> rawRows) {
        if (anchors.isEmpty()) {
            return List.of(new Copy(List.of(), rawRows));
        }
        TreeMap<List<Object>, List<Map<Long, Object>>> byKey = new TreeMap<>(ReportLayoutExhaustiveTest::compareKeys);
        for (Map<Long, Object> row : rawRows) {
            List<Object> key = new ArrayList<>(anchors.size());
            for (Cell anchor : anchors) {
                key.add(row.get(anchor.content() instanceof Group group ? group.fieldId() : F_ORDER_ID));
            }
            byKey.computeIfAbsent(key, ignored -> new ArrayList<>()).add(row);
        }
        return byKey.entrySet().stream().map(entry -> new Copy(entry.getKey(), entry.getValue())).toList();
    }

    private static Object expectedValue(Cell cell, Copy row, Copy column) {
        List<Map<Long, Object>> rows = row.rows().stream().filter(column.rows()::contains).toList();
        return ReportResult.roundValue(switch (cell.content()) {
            case Text text -> text.text();
            case Group ignored -> (cell.expand() == Expand.DOWN ? row : column).key().getLast();
            case Detail ignored -> row.key().getLast();
            case Value value -> rows.isEmpty() ? null : rows.getFirst().get(value.fieldId());
            case Aggregate aggregate -> aggregate(aggregate.aggregation(), aggregate.fieldId(), rows);
            case ReportTemplate.Formula ignored -> throw new UnsupportedOperationException("none in these templates");
        });
    }

    private static Object aggregate(Aggregation aggregation, long fieldId, List<Map<Long, Object>> rows) {
        List<Object> values = rows.stream().map(row -> row.get(fieldId)).filter(Objects::nonNull).toList();
        return switch (aggregation) {
            case COUNT -> (long) values.size();
            case SUM -> values.stream().map(BigDecimal.class::cast).reduce(BigDecimal::add).orElse(null);
            default -> throw new UnsupportedOperationException(aggregation.name());
        };
    }

    // ---- what QueryService.runReport would answer --------------------------------------------------

    private static Map<String, ReportRows> evaluate(QueryPlan plan, List<Map<Long, Object>> rawRows) {
        if (plan.sources().isEmpty()) {
            return Map.of();
        }
        SourcePlan source = plan.sources().getFirst();
        Map<String, Long> fieldByKey = new HashMap<>();
        Map<String, Object[]> groupValues = new HashMap<>();
        for (ReportQuery.Group group : source.groups()) {
            fieldByKey.put(group.key(), group.fieldId());
            groupValues.put(group.key(), rawRows.stream().map(row -> row.get(group.fieldId())).distinct()
                    .sorted(ReportLayoutExhaustiveTest::compareNullsLast).toArray());
        }
        List<ReportRows.LevelRows> levels = new ArrayList<>();
        for (ReportQuery.Level level : source.levels()) {
            TreeMap<int[], List<Map<Long, Object>>> byNumbers = new TreeMap<>(Arrays::compare);
            for (Map<Long, Object> row : rawRows) {
                int[] numbers = level.groupKeys().stream().mapToInt(key -> 1 + Arrays.asList(groupValues.get(key))
                        .indexOf(row.get(fieldByKey.get(key)))).toArray();
                byNumbers.computeIfAbsent(numbers, ignored -> new ArrayList<>()).add(row);
            }
            // Without groups an aggregate has a row even when there is nothing to aggregate.
            if (level instanceof ReportQuery.Aggregates && level.groupKeys().isEmpty() && rawRows.isEmpty()) {
                byNumbers.put(new int[0], List.of());
            }
            List<ReportRows.Row> rows = new ArrayList<>();
            byNumbers.forEach((numbers, group) -> {
                switch (level) {
                    case ReportQuery.Aggregates aggregates -> rows.add(new ReportRows.Row(numbers, aggregates.measures()
                            .stream().map(m -> aggregate(m.aggregation(), m.fieldId(), group)).toArray()));
                    // The raw rows are in the order of their IDs, by which every detail is sorted.
                    case ReportQuery.Detail detail -> group.forEach(row -> rows.add(new ReportRows.Row(numbers,
                            detail.columns().stream().map(column -> row.get(column.fieldId())).toArray())));
                    case ReportQuery.UniqueValue value -> rows.add(new ReportRows.Row(numbers,
                            new Object[] {group.getFirst().get(value.fieldId())}));
                }
            });
            levels.add(new ReportRows.LevelRows(level.groupKeys(), rows));
        }
        return Map.of(source.source().id(), new ReportRows(levels, groupValues));
    }

    // ---- helpers -----------------------------------------------------------------------------------

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static int compareNullsLast(Object a, Object b) {
        if (a == null || b == null) {
            return a == b ? 0 : a == null ? 1 : -1;
        }
        return ((Comparable) a).compareTo(b);
    }

    private static int compareKeys(List<Object> a, List<Object> b) {
        for (int i = 0; i < a.size(); i++) {
            int compared = compareNullsLast(a.get(i), b.get(i));
            if (compared != 0) {
                return compared;
            }
        }
        return 0;
    }

    private static DatasetLookup.Field field(long id, String name, DataType type) {
        return new DatasetLookup.Field(id, name, (int) id, type, false, name,
                type.isNumeric() ? FieldRole.MEASURE : FieldRole.DIMENSION, null, false);
    }

    private static final class Stats {
        int total;
        int accepted;

        void assertAccepted(int atLeast) {
            System.out.printf("ReportLayoutExhaustiveTest: %,d templates, %,d accepted and laid out%n", total, accepted);
            assertThat(accepted).isGreaterThan(atLeast);
            assertThat(total).isGreaterThan(accepted);
        }
    }
}
