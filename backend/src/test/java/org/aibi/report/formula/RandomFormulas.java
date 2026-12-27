package org.aibi.report.formula;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.aibi.common.error.ApiException;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.template.Templates;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Random formulas in the kinds of report of CR-008 §5.5.4, with what they have to give worked out from the raw rows by the
 * definitions in openapi {@code ReportFormulaContent}: slow, simple, and sharing nothing with the application, neither its
 * parser nor its parents nor its order of copies, nor how it matches the groups of several sources, which
 * {@link CrossReports} has. Two things are worked out:
 * <ul>
 *   <li>{@link #expected}: every copy of every formula, step by step as defined;</li>
 *   <li>{@link #compareTotals}: for whatever {@code SUM} and {@code RUNNING} add up, the formula calculated with the real
 *       totals of the raw rows instead. That both are the same is the promise of {@code NOT_SUMMABLE}.</li>
 * </ul>
 */
public final class RandomFormulas {

    /** Columns of a raw row; the field ID of the samples is 100 + this. */
    public static final int ID = 1;
    public static final int DAY = 2;
    public static final int REGION = 4;
    public static final int CITY = 5;
    public static final int CUSTOMER = 7;
    public static final int QUANTITY = 9;
    public static final int AMOUNT = 10;

    private static final MathContext PRECISION = new MathContext(34, RoundingMode.HALF_UP);
    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Templates.fixtureDatasets();

    private RandomFormulas() {
    }

    // ---- the data ------------------------------------------------------------------------------------

    /**
     * Sorted by {@link #ID}. With empty regions, cities, quantities and amounts; a region whose amounts are all empty;
     * combinations of region and city, and of region and quarter, without a row; quarters without any; and a sum of 0.
     */
    public static List<Object[]> rows(long seed) {
        Random random = new Random(seed);
        List<String> regions = List.of("A", "B", "C", "D");
        List<String> cities = List.of("K", "L", "M", "N", "O");
        List<LocalDate> days = List.of(LocalDate.of(2024, 2, 29), LocalDate.of(2024, 5, 1), LocalDate.of(2024, 12, 31),
                LocalDate.of(2025, 1, 1), LocalDate.of(2025, 8, 15), LocalDate.of(2025, 11, 30));
        List<Object[]> rows = new ArrayList<>();
        for (long id = 1; id <= 36; id++) {
            Object[] row = new Object[12];
            row[ID] = id;
            row[DAY] = days.get(random.nextInt(days.size()));
            row[REGION] = random.nextInt(8) == 0 ? null : regions.get(random.nextInt(4));
            row[CITY] = random.nextInt(10) == 0 ? null : cities.get(random.nextInt(5));
            row[CUSTOMER] = "p" + random.nextInt(6);
            row[QUANTITY] = random.nextInt(5) == 0 ? null : (Object) (long) (random.nextInt(9) - 2);
            row[AMOUNT] = "D".equals(row[REGION]) || random.nextInt(4) == 0 ? null
                    : BigDecimal.valueOf(random.nextInt(200_000) - 40_000, 2);
            rows.add(row);
        }
        // B has two cities with amounts that add up to 0 in one of them.
        rows.add(row(37, "B", "P", "12.34"));
        rows.add(row(38, "B", "P", "-12.34"));
        return rows;
    }

    private static Object[] row(long id, String region, String city, String amount) {
        Object[] row = new Object[12];
        row[ID] = id;
        row[DAY] = LocalDate.of(2025, 2, 3);
        row[REGION] = region;
        row[CITY] = city;
        row[CUSTOMER] = "p1";
        row[QUANTITY] = 3L;
        row[AMOUNT] = new BigDecimal(amount);
        return row;
    }

    // ---- the reports ---------------------------------------------------------------------------------

    /** The only source of the reports on the samples. */
    private static final int ONLY = 0;

    /** What a cell of a template holds. */
    enum Content { GROUP, DETAIL, VALUE, SUM, COUNT, COUNT_DISTINCT, MIN, MAX }

    /** @param grain {@code null} but for a group of dates */
    record Bound(int source, Content content, int column, TimeGrain grain) {

        Bound(Content content, int column) {
            this(ONLY, content, column, null);
        }
    }

    /**
     * @param down   by row of the template, the expanding cells its cells repeat with, from outermost to innermost
     * @param right  the same by column
     * @param bound  the cells that formulas may refer to, besides formulas
     * @param links  by source and cell of a group of another source, the column that has its values
     * @param places for formulas
     */
    record Kind(Function<String[], ObjectNode> template, Map<String, List<String>> down, Map<String, List<String>> right,
            Map<String, Bound> bound, Map<Integer, Map<String, Integer>> links, List<String> places) {

        Kind(Function<String[], ObjectNode> template, Map<String, List<String>> down, Map<String, List<String>> right,
                Map<String, Bound> bound, List<String> places) {
            this(template, down, right, bound, Map.of(), places);
        }

        /** The cells that repeat a cell, itself when it expands; first those down. */
        List<String> down(String cell) {
            // An expanding cell repeats with those outside of it.
            List<String> all = down.getOrDefault(cell.substring(1), List.of());
            return all.contains(cell) ? all.subList(0, all.indexOf(cell) + 1) : isRight(cell) ? List.of() : all;
        }

        List<String> right(String cell) {
            List<String> all = right.getOrDefault(cell.substring(0, 1), List.of());
            return all.contains(cell) ? all.subList(0, all.indexOf(cell) + 1) : all;
        }

        private boolean isRight(String cell) {
            return right.values().stream().anyMatch(cells -> cells.contains(cell));
        }

        /**
         * Those a formula in this place may refer to, and those a function may add up there. Of several sources nearly all
         * formulas would be refused otherwise.
         */
        List<String> related(String place, Collection<String> cells) {
            Set<String> own = Set.copyOf(anchors(place));
            return cells.stream().filter(cell -> {
                List<String> others = anchors(cell);
                return own.containsAll(others) || others.containsAll(own);
            }).toList();
        }

        /** {@link #related}, and more often those with the very same copies, which only then can be added up. */
        List<String> within(String place, List<String> cells) {
            List<String> related = new ArrayList<>(related(place, cells));
            for (String cell : List.copyOf(related)) {
                if (!cell.equals(place) && anchors(cell).equals(anchors(place))) {
                    related.addAll(List.of(cell, cell));
                }
            }
            return related.isEmpty() ? cells : related;
        }

        boolean isUnderDetail(String cell) {
            return down(cell).stream().anyMatch(anchor -> bound.get(anchor).content == Content.DETAIL);
        }

        /** The one that is a row of the data. */
        String detail() {
            return bound.entrySet().stream().filter(entry -> entry.getValue().content == Content.DETAIL)
                    .map(Map.Entry::getKey).findFirst().orElseThrow();
        }

        List<String> anchors(String cell) {
            return Stream.concat(down(cell).stream(), right(cell).stream()).toList();
        }
    }

    private static final Bound AMOUNTS = new Bound(Content.SUM, AMOUNT);
    private static final Bound QUANTITIES = new Bound(Content.SUM, QUANTITY);
    private static final Bound QUARTERS = new Bound(ONLY, Content.GROUP, DAY, TimeGrain.QUARTER);
    private static final Bound YEARS = new Bound(ONLY, Content.GROUP, DAY, TimeGrain.YEAR);

    private static final Kind TWO_LEVELS = new Kind(FormulaTemplates::twoLevels, Map.of("3", List.of("A3", "B3"), "4",
            List.of("A3")), Map.of(), Map.ofEntries(Map.entry("A3", new Bound(Content.GROUP, REGION)),
                    Map.entry("B3", new Bound(Content.GROUP, CITY)), Map.entry("C3", AMOUNTS),
                    Map.entry("D3", new Bound(Content.COUNT_DISTINCT, CUSTOMER)),
                    Map.entry("K3", new Bound(Content.COUNT, ID)), Map.entry("L3", QUANTITIES),
                    Map.entry("M3", new Bound(Content.MAX, AMOUNT)), Map.entry("C4", AMOUNTS),
                    Map.entry("K4", new Bound(Content.COUNT, ID)), Map.entry("L4", QUANTITIES), Map.entry("C5", AMOUNTS),
                    Map.entry("L5", QUANTITIES)),
            // N3 is a VALUE, which these rows have several of.
            List.of("N3", "E3", "F3", "G3", "H3", "E4", "F4", "G4", "H4", "E5", "F5", "G5"));
    private static final Kind CROSSTAB = new Kind(FormulaTemplates::crosstab, Map.of("4", List.of("A4")),
            Map.of("C", List.of("C2"), "D", List.of("C2")), Map.of("C2", QUARTERS, "A4",
                    new Bound(Content.GROUP, REGION), "C4", AMOUNTS, "C5", AMOUNTS, "F5", AMOUNTS),
            List.of("D3", "D4", "D5", "F4", "G4", "H4", "G5", "H5"));
    private static final Kind DETAIL_ROWS = new Kind(FormulaTemplates::detailRows, Map.of("2", List.of("A2", "B2")),
            Map.of(), Map.of("A2", new Bound(Content.GROUP, CITY), "B2", new Bound(Content.DETAIL, ID), "C2",
                    new Bound(Content.VALUE, QUANTITY), "D2", new Bound(Content.VALUE, AMOUNT)),
            List.of("E2", "F2", "G2", "H2", "I2", "E3", "F3", "G3"));
    private static final Kind TWO_BLOCKS = new Kind(FormulaTemplates::twoBlocks, Map.of("3", List.of("A3"), "5",
            List.of("A5")), Map.of(), Map.of("A3", new Bound(Content.GROUP, REGION), "C3", AMOUNTS, "D3", QUANTITIES,
                    "A5", new Bound(Content.GROUP, CITY), "C5", AMOUNTS, "D5", QUANTITIES, "C7", AMOUNTS, "D7", QUANTITIES),
            List.of("E3", "F3", "G3", "E5", "F5", "G5", "E7", "F7"));
    /** The shape of T1: what belongs to a city comes again in other regions, and so do cities. */
    private static final Kind THREE_LEVELS_DOWN = new Kind(FormulaTemplates::threeLevelsDown,
            Map.of("2", List.of("A2", "B2", "C2"), "3", List.of("A2", "B2"), "4", List.of("A2")), Map.of(),
            Map.ofEntries(Map.entry("A2", new Bound(Content.GROUP, REGION)),
                    Map.entry("B2", new Bound(Content.GROUP, CITY)), Map.entry("C2", new Bound(Content.DETAIL, ID)),
                    Map.entry("D2", new Bound(Content.VALUE, QUANTITY)), Map.entry("E2", new Bound(Content.VALUE, AMOUNT)),
                    Map.entry("D3", QUANTITIES), Map.entry("E3", AMOUNTS), Map.entry("D4", QUANTITIES),
                    Map.entry("E4", AMOUNTS), Map.entry("D5", QUANTITIES), Map.entry("E5", AMOUNTS)),
            List.of("F2", "G2", "H2", "I2", "F3", "G3", "H3", "F4", "G4", "H4", "F5", "G5"));
    private static final Kind THREE_LEVELS_ACROSS = new Kind(FormulaTemplates::threeLevelsAcross, Map.of(),
            Map.of("B", List.of("B2", "B3", "B4"), "C", List.of("B2", "B3"), "D", List.of("B2")),
            Map.ofEntries(Map.entry("B2", new Bound(Content.GROUP, REGION)),
                    Map.entry("B3", new Bound(Content.GROUP, CITY)), Map.entry("B4", QUARTERS),
                    Map.entry("B5", AMOUNTS), Map.entry("B6", QUANTITIES), Map.entry("C5", AMOUNTS),
                    Map.entry("C6", QUANTITIES), Map.entry("D5", AMOUNTS), Map.entry("D6", QUANTITIES),
                    Map.entry("E5", AMOUNTS), Map.entry("E6", QUANTITIES)),
            List.of("B7", "B8", "B9", "B10", "C7", "C8", "C9", "D7", "D8", "D9", "E7", "E8"));
    private static final Kind TWO_LEVELS_BOTH_WAYS = new Kind(FormulaTemplates::twoLevelsBothWays,
            Map.of("4", List.of("A4", "B4"), "5", List.of("A4")),
            Map.of("C", List.of("C2", "C3"), "D", List.of("C2", "C3"), "E", List.of("C2"), "F", List.of("C2")),
            Map.ofEntries(Map.entry("C2", YEARS), Map.entry("C3", QUARTERS),
                    Map.entry("A4", new Bound(Content.GROUP, REGION)), Map.entry("B4", new Bound(Content.GROUP, CITY)),
                    Map.entry("C4", AMOUNTS), Map.entry("C5", AMOUNTS), Map.entry("C6", AMOUNTS), Map.entry("E4", AMOUNTS),
                    Map.entry("E5", AMOUNTS), Map.entry("E6", AMOUNTS), Map.entry("G4", AMOUNTS), Map.entry("G5", AMOUNTS),
                    Map.entry("G6", AMOUNTS)),
            List.of("D4", "D5", "D6", "F4", "F5", "F6", "H4", "H5", "H6", "I4", "I5", "I6"));
    private static final List<Kind> KINDS = List.of(TWO_LEVELS, CROSSTAB, DETAIL_ROWS, TWO_BLOCKS, THREE_LEVELS_DOWN,
            THREE_LEVELS_ACROSS, TWO_LEVELS_BOTH_WAYS);

    /** A report with formulas that can be saved. */
    public static final class Report {

        private static final List<String> ALIGNS = List.of("LEFT", "RIGHT", "CENTER");
        /** How many cells can have a style of their own: 9 numbers of decimals, 3 aligns, 2 types, with grouping or not. */
        static final int MAX_COMPARED = 9 * 3 * 2 * 2;

        private final Kind kind;
        private final Set<String> descending = new HashSet<>();
        /** By place, in the order in which they were written: each only refers to those before. */
        private final Map<String, Node> formulas = new LinkedHashMap<>();

        Report(Kind kind) {
            this.kind = kind;
        }

        Kind kind() {
            return kind;
        }

        Map<String, Node> formulas() {
            return formulas;
        }

        /** The cells to look at in the result: the formulas, and of several sources also what they refer to. */
        private List<String> compared() {
            return kind.links.isEmpty() ? List.copyOf(formulas.keySet())
                    : Stream.concat(kind.bound.keySet().stream().sorted(), formulas.keySet().stream()).toList();
        }

        /** Every cell to look at has a style of its own, from which {@link #copies} tells it. */
        public ObjectNode template() {
            ObjectNode template = kind.template.apply(formulas.entrySet().stream()
                    .flatMap(entry -> Stream.of(entry.getKey(), entry.getValue().text())).toArray(String[]::new));
            List<String> places = compared();
            List<JsonNode> cells = template.get("cells").valueStream().toList();
            for (int i = 0; i < cells.size(); i++) {
                String name = name(cells.get(i));
                ObjectNode content = (ObjectNode) cells.get(i).get("content");
                if (descending.contains(name)) {
                    content.put("direction", "DESC");
                }
                int index = places.indexOf(name);
                if (index >= 0) {
                    ObjectNode style = ((ObjectNode) cells.get(i)).putObject("style");
                    ObjectNode format = style.putObject("numberFormat").put("decimals", index % 9)
                            .put("type", index / 27 % 2 == 0 ? "DECIMAL" : "PERCENT");
                    style.put("align", ALIGNS.get(index / 9 % 3));
                    if (index >= MAX_COMPARED) {
                        throw new AssertionError("not enough styles for " + places);
                    } else if (index >= 54) {
                        format.put("grouping", true);
                    }
                }
            }
            if (kind == TWO_LEVELS && !places.contains("N3")) {
                // A VALUE.
                for (int i = cells.size() - 1; i >= 0; i--) {
                    if (name(cells.get(i)).equals("N3")) {
                        ((ArrayNode) template.get("cells")).remove(i);
                    }
                }
            }
            return template;
        }

        private static String name(JsonNode cell) {
            return cell.get("id").asString().substring(2).toUpperCase();
        }

        /** The values in a result as sent to the client, as {@link #expected} has them. */
        public Map<String, List<String>> copies(JsonNode result) {
            List<String> places = compared();
            Map<String, List<String>> copies = new LinkedHashMap<>();
            places.forEach(place -> copies.put(place, new ArrayList<>()));
            for (JsonNode cell : result.get("cells")) {
                JsonNode style = result.get("styles").get(cell.get("style").asInt());
                if (style.has("numberFormat")) {
                    int index = style.at("/numberFormat/decimals").asInt()
                            + 9 * ALIGNS.indexOf(style.get("align").asString())
                            + (style.at("/numberFormat/type").asString().equals("DECIMAL") ? 0 : 27)
                            + (style.at("/numberFormat/grouping").asBoolean(false) ? 54 : 0);
                    JsonNode value = cell.get("value");
                    copies.get(places.get(index)).add(value.isNull() ? null : value.isNumber()
                            ? value.decimalValue().stripTrailingZeros().toPlainString() : value.asString());
                }
            }
            return copies;
        }

        @Override
        public String toString() {
            return formulas.entrySet().stream().map(entry -> entry.getKey() + " = " + entry.getValue().text())
                    .collect(Collectors.joining("; ")) + "; descending " + descending;
        }
    }

    /** @param index chooses the kind of report */
    public static Report report(Random random, int index) {
        return report(random, KINDS.get(index % KINDS.size()), DATASETS, 150);
    }

    /** @param kind that can be saved without any formula */
    static Report report(Random random, Kind kind, Map<Long, DatasetLookup.Dataset> datasets, int maxAttempts) {
        Report report = new Report(kind);
        new TreeMap<>(kind.bound).forEach((cell, bound) -> {
            if (bound.content == Content.GROUP && random.nextInt(4) == 0) {
                report.descending.add(cell);
            }
        });
        List<String> cells = new ArrayList<>(kind.bound.keySet().stream().sorted().toList());
        List<String> summed = new ArrayList<>();
        List<String> places = new ArrayList<>(kind.places);
        for (int attempts = 0; attempts < maxAttempts && !places.isEmpty(); attempts++) {
            // The cells to be totalled first: they are at the front.
            String place = places.get(Math.min(random.nextInt(places.size()), random.nextInt(places.size())));
            Generator generator = kind.links.isEmpty() || random.nextInt(8) == 0
                    ? new Generator(random, cells, List.copyOf(report.formulas.keySet()), summed)
                    : new Generator(random, kind.within(place, cells), kind.related(place, report.formulas.keySet()),
                            kind.related(place, summed));
            Node formula = kind.links.isEmpty() || random.nextInt(3) > 0 ? generator.formula()
                    : generator.ofTwoSources(kind, place);
            report.formulas.put(place, formula);
            try {
                Templates.validate(report.template(), datasets);
                places.remove(place);
                cells.add(place);
                if (generator.maybeSummable(formula)) {
                    summed.add(place);
                }
            } catch (ApiException refused) {
                report.formulas.remove(place);
            }
        }
        return report;
    }

    // ---- formulas ------------------------------------------------------------------------------------

    sealed interface Node {

        String text();
    }

    private record Num(String text) implements Node {
    }

    private record Quoted(String value) implements Node {
        @Override
        public String text() {
            return '"' + value + '"';
        }
    }

    private record Ref(String cell) implements Node {
        @Override
        public String text() {
            return cell;
        }
    }

    private record Minus(Node operand) implements Node {
        @Override
        public String text() {
            return "-" + operand.text();
        }
    }

    private record Binary(String op, Node left, Node right) implements Node {
        @Override
        public String text() {
            return "(" + left.text() + " " + op + " " + right.text() + ")";
        }
    }

    /** One of the functions over all copies, with the cell first. */
    record Total(String function, String cell, boolean all) implements Node {
        @Override
        public String text() {
            return function + "(" + cell + (all ? ", ALL)" : ")");
        }
    }

    /** {@code PREV_PERIOD}, {@code PREV_ROW} or {@code RUNNING}. */
    record Along(String function, String cell, String direction, int periods) implements Node {
        @Override
        public String text() {
            return function + "(" + cell + (direction == null ? "" : ", " + direction)
                    + (periods == 1 ? ")" : ", " + periods + ")");
        }
    }

    /** Any other function. */
    private record Call(String function, List<Node> parameters) implements Node {
        @Override
        public String text() {
            return function + parameters.stream().map(Node::text).collect(Collectors.joining(", ", "(", ")"));
        }
    }

    /**
     * @param cells    to refer to, with the formulas
     * @param summable formulas that may be worth a {@code SUM}
     */
    private record Generator(Random random, List<String> cells, List<String> formulas, List<String> summable) {

        /** Also what is not: it takes a refusal then, and shows if there is none. */
        boolean maybeSummable(Node formula) {
            return formula instanceof Total total && total.function.equals("SUM")
                    || formula instanceof Call call && call.function.equals("IFNULL")
                    || formula instanceof Binary binary && List.of("+", "-", "*").contains(binary.op);
        }

        Node formula() {
            if (!summable.isEmpty() && random.nextInt(3) == 0) {
                String cell = summable.get(random.nextInt(summable.size()));
                Node sum = random.nextInt(4) == 0 ? new Along("RUNNING", cell, direction(), 1)
                        : new Total("SUM", cell, random.nextInt(4) == 0);
                return random.nextInt(3) == 0
                        ? new Binary(pick("+", "-"), new Call("IFNULL", List.of(sum, new Num("0"))), filled()) : sum;
            }
            return switch (random.nextInt(10)) {
                case 0 -> condition(2);
                case 1 -> new Call("IF", List.of(condition(1), new Quoted("yes"), new Quoted("no")));
                case 2 -> anyCell();
                case 3, 4 -> total();
                case 5 -> new Along("RUNNING", cell(), direction(), 1);
                // What can be added up: a sum of what is never empty.
                case 6, 7 -> new Binary(pick("+", "-"), filled(), filled());
                default -> number(1 + random.nextInt(3));
            };
        }

        /** Compares what two sources have to say, as reports mostly do: a share, a difference, the growth. */
        Node ofTwoSources(Kind kind, String place) {
            List<String> withData = cells.stream().filter(kind.bound::containsKey).toList();
            if (withData.isEmpty()) {
                return formula();
            }
            String cell = withData.get(random.nextInt(withData.size()));
            List<String> others = withData.stream()
                    .filter(other -> kind.bound.get(other).source != kind.bound.get(cell).source).toList();
            if (others.isEmpty()) {
                return formula();
            }
            Node one = here(kind, place, cell);
            Node other = here(kind, place, others.get(random.nextInt(others.size())));
            return switch (random.nextInt(8)) {
                case 0 -> new Binary("/", one, other);
                case 1 -> new Binary("-", new Binary("/", one, other), new Num("1"));
                case 2 -> new Binary(pick("+", "-", "*"), one, other);
                case 3 -> new Call("IF", List.of(new Call("ISNULL", List.of(other)), one, other));
                case 4 -> new Call("IFNULL", List.of(one, other));
                default -> new Binary(pick("+", "-"), new Call("IFNULL", List.of(one, new Num("0"))),
                        new Call("IFNULL", List.of(other, new Num("0"))));
            };
        }

        private Node here(Kind kind, String place, String cell) {
            if (random.nextInt(5) == 0) {
                return new Total(pick("MIN", "MAX", "COUNT", "SUM"), cell, true);
            }
            if (!kind.anchors(place).containsAll(kind.anchors(cell))) {
                return new Total(pick("SUM", "SUM", "COUNT", "MAX"), cell, false);
            }
            List<String> periods = Stream.of(kind.down(cell), kind.right(cell)).filter(anchors -> !anchors.isEmpty())
                    .map(List::getLast).filter(direction -> kind.bound.get(direction).grain != null).toList();
            return !periods.isEmpty() && random.nextInt(3) == 0
                    ? new Along(pick("PREV_PERIOD", "PREV_PERIOD", "RUNNING"), cell,
                            periods.get(random.nextInt(periods.size())), 1)
                    : new Ref(cell);
        }

        private Node filled() {
            Node cell = random.nextBoolean() ? new Total(pick("SUM", "SUM", "COUNT"), cell(), false) : new Ref(cell());
            Node value = switch (random.nextInt(4)) {
                case 0 -> new Binary("*", cell, constant());
                case 1 -> new Binary("*", cell, new Ref(cell()));
                default -> cell;
            };
            return switch (random.nextInt(8)) {
                case 0, 1 -> value;
                case 2 -> new Call("IFNULL", List.of(value, new Num("5")));
                default -> new Call("IFNULL", List.of(value, new Num("0")));
            };
        }

        private Node total() {
            Node total = new Total(pick("SUM", "SUM", "SUM", "AVG", "COUNT", "MIN", "MAX"), cell(), random.nextInt(4) == 0);
            return random.nextInt(4) == 0 ? new Binary(pick("*", "/"), total, constant()) : total;
        }

        private Node anyCell() {
            return switch (random.nextInt(5)) {
                case 0 -> new Along("PREV_ROW", cell(), direction(), 1);
                case 1 -> new Along("PREV_PERIOD", cell(), direction(), 1 + random.nextInt(3));
                case 2 -> new Total(pick("MIN", "MAX", "COUNT"), cell(), random.nextBoolean());
                default -> new Ref(cell());
            };
        }

        private Node number(int depth) {
            if (depth == 0) {
                return switch (random.nextInt(8)) {
                    case 0 -> constant();
                    case 1, 2 -> total();
                    case 3 -> anyCell();
                    case 4 -> new Along("RUNNING", cell(), direction(), 1);
                    default -> new Ref(cell());
                };
            }
            return switch (random.nextInt(11)) {
                case 0, 1, 2 -> new Binary(pick("+", "-"), number(depth - 1), number(depth - 1));
                case 3 -> new Binary("*", number(depth - 1), number(depth - 1));
                case 4, 5 -> new Binary("/", number(depth - 1), number(depth - 1));
                case 6 -> new Call("IFNULL", List.of(number(depth - 1),
                        random.nextBoolean() ? new Num("0") : number(depth - 1)));
                case 7 -> new Minus(number(depth - 1));
                case 8 -> new Call("IF", List.of(condition(depth - 1), number(depth - 1), number(depth - 1)));
                case 9 -> new Call("ROUND", List.of(number(depth - 1), new Num(String.valueOf(random.nextInt(4)))));
                default -> new Call("ABS", List.of(number(depth - 1)));
            };
        }

        private Node condition(int depth) {
            return random.nextInt(4) == 0 ? new Call("ISNULL", List.of(anyCell()))
                    : new Binary(pick("=", "<>", "<", ">", "<=", ">="), number(Math.max(0, depth - 1)),
                            number(Math.max(0, depth - 1)));
        }

        private Node constant() {
            Node number = new Num(pick("2", "0.5", "3", "1.25", "7"));
            return random.nextInt(4) == 0 ? new Minus(number) : number;
        }

        /** Formulas more often than their number. */
        private String cell() {
            List<String> from = !formulas.isEmpty() && random.nextInt(3) == 0 ? formulas : cells;
            return from.get(random.nextInt(from.size()));
        }

        private String direction() {
            return random.nextInt(3) == 0 ? cells.get(random.nextInt(cells.size())) : null;
        }

        private String pick(String... choices) {
            return choices[random.nextInt(choices.length)];
        }
    }

    // ---- what they have to give ----------------------------------------------------------------------

    /**
     * By place, every copy in the order of the result, line by line; numbers rounded to 8 decimal places as plain text.
     *
     * @param rows sorted by {@link #ID}
     */
    public static Map<String, List<String>> expected(Report report, List<Object[]> rows) {
        return expected(new Calculation(report, Map.of(ONLY, rows)));
    }

    static Map<String, List<String>> expected(Calculation calculation) {
        Map<String, List<String>> expected = new LinkedHashMap<>();
        calculation.report.compared().forEach(place -> expected.put(place, calculation.copies(place).stream()
                .map(copy -> text(calculation.value(place, copy))).toList()));
        return expected;
    }

    private static String text(Object value) {
        if (!(value instanceof BigDecimal number)) {
            return value == null ? null : value.toString();
        }
        BigDecimal rounded = number.setScale(8, RoundingMode.HALF_UP);
        return rounded.signum() == 0 ? "0" : rounded.stripTrailingZeros().toPlainString();
    }

    /**
     * Compares each {@code SUM} and {@code RUNNING} in the report with the same worked out from real totals.
     *
     * @param counts how many of each kind there were, added up
     */
    public static void compareTotals(Report report, List<Object[]> rows, Map<String, Integer> counts) {
        compareTotals(new Calculation(report, Map.of(ONLY, rows)), counts);
    }

    static void compareTotals(Calculation calculation, Map<String, Integer> counts) {
        Report report = calculation.report;
        report.formulas.forEach((place, formula) -> visit(formula, node -> {
            String cell = node instanceof Total total && total.function.equals("SUM") ? total.cell
                    : node instanceof Along along && along.function.equals("RUNNING") ? along.cell : null;
            if (cell == null) {
                return;
            }
            boolean ofFormula = report.formulas.containsKey(cell);
            String what = node instanceof Along ? ofFormula ? "RUNNING of a formula" : "RUNNING" : !ofFormula ? "SUM"
                    : contains(report.formulas.get(cell), "SUM") ? "nested SUM" : "SUM of a formula";
            String ofSources = calculation.referred(cell).stream().map(bound -> report.kind.bound.get(bound).source)
                    .distinct().count() > 1 ? " of several sources" : "";
            for (Map<String, Object> copy : calculation.copies(place)) {
                Scope scope = node instanceof Total total ? calculation.scope(total, copy)
                        : calculation.scope((Along) node, copy);
                Object added = calculation.value(node, copy);
                Object real = calculation.copies(cell).stream().anyMatch(scope::contains)
                        ? calculation.realTotal(cell, scope) : null;
                if (!same(added, real)) {
                    throw new AssertionError(place + ": " + node.text() + " is " + text(added) + " in " + copy.values()
                            + ", but with real totals " + text(real));
                }
                counts.merge(what + ofSources, 1, Integer::sum);
            }
        }));
    }

    private static boolean same(Object one, Object other) {
        return one == null || other == null ? one == other
                : ((BigDecimal) one).subtract((BigDecimal) other).abs().compareTo(new BigDecimal("1E-20")) < 0;
    }

    private static boolean contains(Node formula, String function) {
        boolean[] found = new boolean[1];
        visit(formula, node -> found[0] |= node instanceof Total total && total.function.equals(function));
        return found[0];
    }

    static void visit(Node node, Consumer<Node> visitor) {
        visitor.accept(node);
        switch (node) {
            case Minus minus -> visit(minus.operand, visitor);
            case Binary binary -> {
                visit(binary.left, visitor);
                visit(binary.right, visitor);
            }
            case Call call -> call.parameters.forEach(parameter -> visit(parameter, visitor));
            default -> { }
        }
    }

    /** There is more than one value in a group, so the report is refused. */
    @SuppressWarnings("serial")
    static final class NotUniqueException extends RuntimeException {

        NotUniqueException(String cell) {
            super(cell, null, false, false);
        }
    }

    /**
     * Which raw rows of a source and which copies are added up; copies are told by the value of each cell that repeats
     * them.
     */
    private record Scope(BiPredicate<Integer, Object[]> rows, Predicate<Map<String, Object>> copies) {

        boolean contains(Map<String, Object> copy) {
            return copies.test(copy);
        }
    }

    /** A copy of a cell is the value of each expanding cell it repeats with; of a detail that is the row itself. */
    static final class Calculation {

        private final Report report;
        private final Kind kind;
        private final Map<Integer, List<Object[]>> rows;
        private final Map<String, List<Map<String, Object>>> copies = new HashMap<>();
        private final Map<List<String>, Set<Map<String, Object>>> shown = new HashMap<>();
        private final Map<String, Map<Map<String, Object>, Object>> values = new HashMap<>();

        /** @param rows by source, those that pass its filters, sorted by {@link #ID} */
        Calculation(Report report, Map<Integer, List<Object[]>> rows) {
            this.report = report;
            this.kind = report.kind;
            this.rows = rows;
        }

        List<Map<String, Object>> copies(String cell) {
            return copies.computeIfAbsent(cell, ignored -> {
                List<Map<String, Object>> all = new ArrayList<>();
                for (Map<String, Object> down : along(kind.down(cell))) {
                    for (Map<String, Object> right : along(kind.right(cell))) {
                        Map<String, Object> copy = new LinkedHashMap<>(down);
                        copy.putAll(right);
                        all.add(copy);
                    }
                }
                return all;
            });
        }

        private List<Map<String, Object>> along(List<String> expanding) {
            List<Map<String, Object>> found = List.of(Map.of());
            for (String cell : expanding) {
                List<Map<String, Object>> next = new ArrayList<>();
                // Its source alone says which there are.
                int source = kind.bound.get(cell).source;
                for (Map<String, Object> outer : found) {
                    rowsIn(source, outer).map(row -> keyOf(cell, source, row)).distinct().sorted(order(cell))
                            .forEach(key -> {
                                Map<String, Object> copy = new LinkedHashMap<>(outer);
                                copy.put(cell, key);
                                next.add(copy);
                            });
                }
                found = next;
            }
            return found;
        }

        /** The rows of a source that belong to a copy. */
        Stream<Object[]> rowsIn(int source, Map<String, Object> copy) {
            return rows.get(source).stream().filter(row -> isIn(source, row, copy));
        }

        private boolean isIn(int source, Object[] row, Map<String, Object> copy) {
            return copy.entrySet().stream()
                    .allMatch(entry -> Objects.equals(keyOf(entry.getKey(), source, row), entry.getValue()));
        }

        /** What a row says to a group of its source, or to one of another source with the column linked to it. */
        private Object keyOf(String expanding, int source, Object[] row) {
            Bound bound = kind.bound.get(expanding);
            if (bound.content == Content.DETAIL) {
                return row;
            }
            Object value = row[bound.source == source ? bound.column : kind.links.get(source).get(expanding)];
            if (value == null || bound.grain == null) {
                return value;
            }
            LocalDate day = (LocalDate) value;
            return switch (bound.grain) {
                case DAY -> day;
                case WEEK -> day.minusDays(day.getDayOfWeek().getValue() - 1);
                case MONTH -> LocalDate.of(day.getYear(), day.getMonth(), 1);
                case QUARTER -> LocalDate.of(day.getYear(), (day.getMonthValue() - 1) / 3 * 3 + 1, 1);
                case YEAR -> LocalDate.of(day.getYear(), 1, 1);
            };
        }

        /** Whether the report has a copy of these cells for a row: a source may have groups that their owner does not. */
        boolean isShown(List<String> expanding, int source, Object[] row) {
            return shown.computeIfAbsent(expanding, ignored -> new HashSet<>(along(expanding)))
                    .contains(copyOf(expanding, source, row));
        }

        /** The copy of these cells that a row belongs to. */
        Map<String, Object> copyOf(Collection<String> expanding, int source, Object[] row) {
            Map<String, Object> copy = new HashMap<>();
            expanding.forEach(cell -> copy.put(cell, keyOf(cell, source, row)));
            return copy;
        }

        /** The rows of a source that a cell shows in one of its copies. */
        private Stream<Object[]> shownRows(String cell, int source) {
            return kind.links.isEmpty() ? rows.get(source).stream() : rows.get(source).stream()
                    .filter(row -> isShown(kind.down(cell), source, row) && isShown(kind.right(cell), source, row));
        }

        /** The cells with data that a cell gets its value from, itself when it is one. */
        Set<String> referred(String cell) {
            Node formula = report.formulas.get(cell);
            Set<String> referred = new HashSet<>();
            if (formula == null) {
                referred.add(cell);
            } else {
                visit(formula, node -> {
                    String next = switch (node) {
                        case Ref ref -> ref.cell;
                        case Total total -> total.cell;
                        case Along along -> along.cell;
                        default -> null;
                    };
                    if (next != null) {
                        referred.addAll(referred(next));
                    }
                });
            }
            return referred;
        }

        private Comparator<Object> order(String expanding) {
            Comparator<Object> ascending = (one, other) -> switch (one) {
                case Object[] row -> ((Long) row[ID]).compareTo((Long) ((Object[]) other)[ID]);
                case LocalDate date -> date.compareTo((LocalDate) other);
                case Long number -> number.compareTo((Long) other);
                default -> ((String) one).compareTo((String) other);
            };
            return Comparator.nullsLast(report.descending.contains(expanding) ? ascending.reversed() : ascending);
        }

        /** @param copy of the cell, or of one that repeats with more */
        Object value(String cell, Map<String, Object> copy) {
            Map<String, Object> own = new LinkedHashMap<>();
            kind.anchors(cell).forEach(anchor -> {
                if (!copy.containsKey(anchor)) {
                    throw new AssertionError(cell + " has several copies in one of " + copy.keySet());
                }
                own.put(anchor, copy.get(anchor));
            });
            Map<Map<String, Object>, Object> known = values.computeIfAbsent(cell, ignored -> new HashMap<>());
            if (!known.containsKey(own)) {
                Node formula = report.formulas.get(cell);
                known.put(own, formula != null ? value(formula, own) : boundValue(cell, own));
            }
            return known.get(own);
        }

        private Object boundValue(String cell, Map<String, Object> copy) {
            Bound bound = kind.bound.get(cell);
            return switch (bound.content) {
                case GROUP -> typed(copy.get(cell));
                case DETAIL -> typed(((Object[]) copy.get(cell))[bound.column]);
                case VALUE -> {
                    if (kind.isUnderDetail(cell)) {
                        yield typed(((Object[]) copy.get(kind.detail()))[bound.column]);
                    }
                    List<Object> found = rowsIn(bound.source, copy).map(row -> row[bound.column]).distinct().toList();
                    if (found.size() > 1) {
                        throw new NotUniqueException(cell);
                    }
                    yield found.isEmpty() ? null : typed(found.getFirst());
                }
                default -> aggregate(bound, rowsIn(bound.source, copy));
            };
        }

        private static Object aggregate(Bound bound, Stream<Object[]> rows) {
            List<Object> found = rows.map(row -> typed(row[bound.column])).filter(Objects::nonNull).toList();
            return switch (bound.content) {
                case COUNT -> BigDecimal.valueOf(found.size());
                case COUNT_DISTINCT -> BigDecimal.valueOf(Set.copyOf(found).size());
                case SUM -> found.stream().map(BigDecimal.class::cast).reduce(BigDecimal::add).orElse(null);
                case MIN, MAX -> total(bound.content.name(), found);
                default -> throw new IllegalArgumentException(bound.toString());
            };
        }

        /** Every number is a {@code BigDecimal} in a formula. */
        private static Object typed(Object value) {
            return value instanceof Number ? new BigDecimal(value.toString()) : value;
        }

        Object value(Node node, Map<String, Object> copy) {
            return switch (node) {
                case Num num -> new BigDecimal(num.text);
                case Quoted quoted -> quoted.value;
                case Ref ref -> value(ref.cell, copy);
                case Minus minus -> binary("*", value(minus.operand, copy), BigDecimal.ONE.negate());
                case Binary binary -> binary(binary.op, value(binary.left, copy), value(binary.right, copy));
                case Total total -> {
                    Scope scope = scope(total, copy);
                    yield total(total.function, copies(total.cell).stream().filter(scope::contains)
                            .map(other -> value(total.cell, other)).filter(Objects::nonNull).toList());
                }
                case Along along -> along.function.equals("RUNNING")
                        ? total("SUM", copies(along.cell).stream().filter(scope(along, copy)::contains)
                                .map(other -> value(along.cell, other)).filter(Objects::nonNull).toList())
                        : previous(along, copy);
                case Call call -> call(call, copy);
            };
        }

        private Object call(Call call, Map<String, Object> copy) {
            Object first = value(call.parameters.getFirst(), copy);
            return switch (call.function) {
                case "ISNULL" -> first == null;
                case "IFNULL" -> first == null ? value(call.parameters.get(1), copy) : first;
                case "IF" -> first == null ? null : value(call.parameters.get(first.equals(true) ? 1 : 2), copy);
                case "ABS" -> first == null ? null : ((BigDecimal) first).abs();
                case "ROUND" -> first == null ? null : ((BigDecimal) first).setScale(
                        Integer.parseInt(call.parameters.get(1).text()), RoundingMode.HALF_UP);
                default -> throw new IllegalArgumentException(call.function);
            };
        }

        @SuppressWarnings("unchecked")
        private static Object binary(String op, Object left, Object right) {
            if (left == null || right == null) {
                return null;
            }
            return switch (op) {
                case "+" -> ((BigDecimal) left).add((BigDecimal) right, PRECISION);
                case "-" -> ((BigDecimal) left).subtract((BigDecimal) right, PRECISION);
                case "*" -> ((BigDecimal) left).multiply((BigDecimal) right, PRECISION);
                case "/" -> ((BigDecimal) right).signum() == 0 ? null
                        : ((BigDecimal) left).divide((BigDecimal) right, PRECISION);
                default -> {
                    int sign = Integer.signum(((Comparable<Object>) left).compareTo(right));
                    yield switch (op) {
                        case "=" -> sign == 0;
                        case "<>" -> sign != 0;
                        case "<" -> sign < 0;
                        case ">" -> sign > 0;
                        case "<=" -> sign <= 0;
                        default -> sign >= 0;
                    };
                }
            };
        }

        @SuppressWarnings("unchecked")
        private static Object total(String function, List<Object> found) {
            if (function.equals("COUNT")) {
                return BigDecimal.valueOf(found.size());
            }
            if (found.isEmpty()) {
                return null;
            }
            Comparator<Object> order = (one, other) -> ((Comparable<Object>) one).compareTo(other);
            return switch (function) {
                case "MIN" -> found.stream().min(order).orElseThrow();
                case "MAX" -> found.stream().max(order).orElseThrow();
                default -> {
                    BigDecimal sum = found.stream().map(BigDecimal.class::cast)
                            .reduce((one, other) -> one.add(other, PRECISION)).orElseThrow();
                    yield function.equals("SUM") ? sum : sum.divide(BigDecimal.valueOf(found.size()), PRECISION);
                }
            };
        }

        private Object previous(Along along, Map<String, Object> copy) {
            String direction = directionOf(along);
            List<Map<String, Object>> line = copies(along.cell).stream()
                    .filter(other -> agree(other, copy, without(along.cell, direction))).toList();
            Object current = copy.get(direction);
            if (along.function.equals("PREV_PERIOD")) {
                if (current == null) {
                    return null;
                }
                LocalDate start = (LocalDate) current;
                LocalDate wanted = switch (kind.bound.get(direction).grain) {
                    case DAY -> start.minusDays(along.periods);
                    case WEEK -> start.minusDays(7L * along.periods);
                    case MONTH -> start.minusMonths(along.periods);
                    case QUARTER -> start.minusMonths(3L * along.periods);
                    case YEAR -> start.minusMonths(12L * along.periods);
                };
                return line.stream().filter(other -> wanted.equals(other.get(direction))).findFirst()
                        .map(other -> value(along.cell, other)).orElse(null);
            }
            for (int i = 1; i < line.size(); i++) {
                if (Objects.equals(line.get(i).get(direction), current)) {
                    return value(along.cell, line.get(i - 1));
                }
            }
            return null;
        }

        String directionOf(Along along) {
            return along.direction != null ? along.direction
                    : Stream.of(kind.down(along.cell), kind.right(along.cell)).filter(anchors -> !anchors.isEmpty())
                            .map(List::getLast).reduce((one, other) -> {
                                throw new AssertionError("which way? " + along.text());
                            }).orElseThrow();
        }

        private List<String> without(String cell, String direction) {
            return kind.anchors(cell).stream().filter(anchor -> !anchor.equals(direction)).toList();
        }

        private static boolean agree(Map<String, Object> one, Map<String, Object> other, Collection<String> anchors) {
            return anchors.stream().allMatch(anchor -> Objects.equals(one.get(anchor), other.get(anchor)));
        }

        Scope scope(Total total, Map<String, Object> copy) {
            Map<String, Object> shared = new HashMap<>();
            if (!total.all) {
                kind.anchors(total.cell).stream().filter(copy::containsKey)
                        .forEach(anchor -> shared.put(anchor, copy.get(anchor)));
            }
            return new Scope((source, row) -> isIn(source, row, shared), other -> agree(other, shared, shared.keySet()));
        }

        Scope scope(Along running, Map<String, Object> copy) {
            String direction = directionOf(running);
            Map<String, Object> outer = new HashMap<>();
            without(running.cell, direction).forEach(anchor -> outer.put(anchor, copy.get(anchor)));
            Predicate<Object> upTo = key -> order(direction).compare(key, copy.get(direction)) <= 0;
            return new Scope((source, row) -> isIn(source, row, outer) && upTo.test(keyOf(direction, source, row)),
                    other -> agree(other, outer, outer.keySet()) && upTo.test(other.get(direction)));
        }

        /** The value the cell would have if it had one copy with all these rows. */
        Object realTotal(String cell, Scope scope) {
            Node formula = report.formulas.get(cell);
            if (formula != null) {
                return realTotal(cell, formula, scope);
            }
            Bound bound = kind.bound.get(cell);
            return aggregate(bound.content == Content.VALUE || bound.content == Content.DETAIL
                    ? new Bound(Content.SUM, bound.column) : bound,
                    shownRows(cell, bound.source).filter(row -> scope.rows.test(bound.source, row)));
        }

        private Object realTotal(String cell, Node node, Scope scope) {
            return switch (node) {
                case Num ignored -> value(node, Map.of());
                case Ref ref -> realTotal(ref.cell, scope);
                case Minus minus -> binary("*", realTotal(cell, minus.operand, scope), BigDecimal.ONE.negate());
                case Binary binary when binary.op.equals("*") && !isConstant(binary.left) && !isConstant(binary.right) -> {
                    // Row by row, as SUM(x * y) of a database.
                    int source = kind.bound.get(kind.detail()).source;
                    yield shownRows(kind.detail(), source).filter(row -> scope.rows.test(source, row))
                            .map(row -> value(node, copyOf(kind.down(kind.detail()), source, row))).filter(Objects::nonNull)
                            .reduce((one, other) -> binary("+", one, other)).orElse(null);
                }
                case Binary binary -> binary(binary.op, realTotal(cell, binary.left, scope),
                        realTotal(cell, binary.right, scope));
                case Call call when call.function.equals("IFNULL") -> {
                    Object value = realTotal(cell, call.parameters.getFirst(), scope);
                    yield value == null ? BigDecimal.ZERO : value;
                }
                // Of no copies at all it is empty, also when they are counts.
                case Total total when total.function.equals("SUM") -> copies(total.cell).stream()
                        .noneMatch(scope::contains) ? null : realTotal(total.cell, scope);
                case Total total when total.function.equals("COUNT") -> total("COUNT", copies(total.cell).stream()
                        .filter(scope::contains).map(copy -> value(total.cell, copy)).filter(Objects::nonNull).toList());
                default -> throw new AssertionError(node.text() + " of " + cell + " cannot be added up, but was accepted");
            };
        }

        private static boolean isConstant(Node node) {
            return node instanceof Num || node instanceof Minus minus && isConstant(minus.operand);
        }
    }
}
