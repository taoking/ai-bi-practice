package org.aibi.report.formula;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.type.DataType;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.report.formula.RandomFormulas.Along;
import org.aibi.report.formula.RandomFormulas.Bound;
import org.aibi.report.formula.RandomFormulas.Calculation;
import org.aibi.report.formula.RandomFormulas.Content;
import org.aibi.report.formula.RandomFormulas.Kind;
import org.aibi.report.formula.RandomFormulas.NotUniqueException;
import org.aibi.report.formula.RandomFormulas.Report;
import org.aibi.report.formula.RandomFormulas.Total;
import org.aibi.report.template.Templates;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Random reports with everything at once (#606): several sources, also of another datasource; up to two groups and details
 * down, up to two groups to the right, a second block; dates by any grain, linked too; parameters with date offsets; and
 * formulas over all of that. {@link RandomFormulas} works out what they have to give from the raw rows, given which rows
 * pass the filters and which column is linked to which group; both are known here without asking the application. Every
 * parent is written out: what the defaults are is up to {@code ReportSourcesRandomTest}.
 */
public final class CrossReports {

    /** Columns of a raw row besides those of {@link RandomFormulas}; the field ID is 100 × the dataset ID + the column. */
    public static final int FIELDS_PER_DATASET = 100;
    private static final int DAY = RandomFormulas.DAY;
    private static final int DUE = 3;
    private static final int REGION = RandomFormulas.REGION;
    private static final int CITY = RandomFormulas.CITY;
    private static final int LEVEL = 6;
    private static final int CUSTOMER = RandomFormulas.CUSTOMER;
    /** Follows from the region. */
    private static final int RATE = 8;
    private static final int QUANTITY = RandomFormulas.QUANTITY;
    private static final int AMOUNT = RandomFormulas.AMOUNT;

    /** By source; 1 and 2 are the same orders, as this month and the last one are. 4 is in another datasource. */
    private static final List<Integer> DATASET_OF = List.of(0, 1, 1, 2, 3);
    public static final Map<Long, DatasetLookup.Dataset> DATASETS = Map.of(1L, dataset(1, 1), 2L, dataset(2, 1), 3L,
            dataset(3, 2));

    private static final List<LocalDate> DAYS = Stream.of("2024-12-31", "2025-01-01", "2025-01-31", "2025-02-28",
            "2025-03-02", "2025-03-03", "2025-03-31", "2025-05-01", "2025-05-31", "2025-08-15").map(LocalDate::parse)
            .toList();
    private static final List<YearMonth> MONTHS = Stream.of("2024-12", "2025-01", "2025-02", "2025-03", "2025-05",
            "2025-06").map(YearMonth::parse).toList();

    private CrossReports() {
    }

    /** How a source is filtered by a parameter. */
    private record Filter(Predicate<Object[]> rows, boolean shifted) {
    }

    /**
     * @param parameters as a request has them
     * @param rows       by dataset, all of them
     */
    public record CrossReport(Report report, Map<String, JsonNode> parameters, Map<Long, List<Object[]>> rows,
            Calculation calculation, Set<Integer> shifted) {

        /** The IDs of the cells with several values in a group that is shown; the report is refused when there are any. */
        public Set<String> notUnique() {
            Kind kind = kind(this);
            return kind.bound().keySet().stream().filter(cell -> kind.bound().get(cell).content() == Content.VALUE)
                    .filter(cell -> {
                        try {
                            calculation.copies(cell).forEach(copy -> calculation.value(cell, copy));
                            return false;
                        } catch (NotUniqueException e) {
                            return true;
                        }
                    }).map(FormulaTemplates::id).collect(Collectors.toSet());
        }

        /** Every copy of every cell, see {@link RandomFormulas#expected}. */
        public Map<String, List<String>> expected() {
            return RandomFormulas.expected(calculation);
        }

        /** See {@link RandomFormulas#compareTotals}: the real totals are those of the rows the report shows. */
        public void compareTotals(Map<String, Integer> counts) {
            RandomFormulas.compareTotals(calculation, counts);
        }

        /** How many groups of the sources are not in the report: of each finest combination of groups that repeats cells. */
        public long unmatchedGroups() {
            Kind kind = kind(this);
            long unmatched = 0;
            for (int source : kind.links().keySet()) {
                Map<Set<String>, String> cells = new HashMap<>();
                kind.bound().forEach((cell, bound) -> {
                    if (bound.source() == source) {
                        cells.put(Set.copyOf(groups(kind, kind.anchors(cell))), cell);
                    }
                });
                for (Map.Entry<Set<String>, String> entry : cells.entrySet()) {
                    Set<String> groups = entry.getKey();
                    if (groups.stream().anyMatch(group -> kind.bound().get(group).source() != source) && cells.keySet()
                            .stream().noneMatch(other -> other.size() > groups.size() && other.containsAll(groups))) {
                        unmatched += calculation.rowsIn(source, Map.of())
                                .filter(row -> !isShown(entry.getValue(), source, row))
                                .map(row -> calculation.copyOf(groups, source, row)).distinct().count();
                    }
                }
            }
            return unmatched;
        }

        private boolean isShown(String cell, int source, Object[] row) {
            Kind kind = kind(this);
            return calculation.isShown(groups(kind, kind.down(cell)), source, row)
                    && calculation.isShown(groups(kind, kind.right(cell)), source, row);
        }

        /**
         * What comes together in each formula that has data of several sources, in its own text or, but for the functions,
         * through other formulas:
         * <ul>
         *   <li>{@code datasources}: the sources are of two datasources;</li>
         *   <li>{@code crosstab}, {@code detail}: something repeats both ways, or with the details;
         *       {@code linked detail}: the details are in groups of another source;</li>
         *   <li>{@code linked dates}, {@code linked VALUE}: a cell repeats with the dates of another source, or is a
         *       {@code VALUE} in groups of another source;</li>
         *   <li>{@code offset}: a source is filtered by a parameter with a date offset;</li>
         *   <li>{@code no row}: a source has no row for a copy that is shown; {@code unmatched}: it has rows without a
         *       copy;</li>
         *   <li>{@code MIN ALL} and the like; {@code PREV_PERIOD linked} and the like: along the dates of another
         *       source.</li>
         * </ul>
         */
        public List<Set<String>> features() {
            Kind kind = kind(this);
            List<Set<String>> all = new ArrayList<>();
            report.formulas().forEach((place, formula) -> {
                Set<String> referred = calculation.referred(place);
                Set<Integer> sources = referred.stream().map(cell -> kind.bound().get(cell).source())
                        .collect(Collectors.toSet());
                if (sources.size() == 1) {
                    return;
                }
                Set<String> features = new HashSet<>();
                if (sources.contains(4)) {
                    features.add("datasources");
                }
                Stream.concat(Stream.of(place), referred.stream()).forEach(cell -> {
                    if (!kind.down(cell).isEmpty() && !kind.right(cell).isEmpty()) {
                        features.add("crosstab");
                    }
                    if (kind.isUnderDetail(cell)) {
                        features.add("detail");
                    }
                });
                referred.forEach(cell -> addFeatures(features, kind, cell));
                RandomFormulas.visit(formula, node -> {
                    if (node instanceof Total total && total.all()) {
                        features.add(total.function() + " ALL");
                    } else if (node instanceof Along along) {
                        Bound direction = kind.bound().get(calculation.directionOf(along));
                        if (direction.grain() != null && calculation.referred(along.cell()).stream()
                                .anyMatch(cell -> kind.bound().get(cell).source() != direction.source())) {
                            features.add(along.function() + " linked");
                        }
                    }
                });
                all.add(features);
            });
            return all;
        }

        private void addFeatures(Set<String> features, Kind kind, String cell) {
            Bound bound = kind.bound().get(cell);
            int source = bound.source();
            if (shifted.contains(source)) {
                features.add("offset");
            }
            List<String> foreign = kind.anchors(cell).stream()
                    .filter(group -> kind.bound().get(group).source() != source).toList();
            if (foreign.isEmpty()) {
                return;
            }
            if (foreign.stream().anyMatch(group -> kind.bound().get(group).grain() != null)) {
                features.add("linked dates");
            }
            if (kind.isUnderDetail(cell)) {
                features.add("linked detail");
            }
            if (bound.content() == Content.VALUE && !kind.isUnderDetail(cell)) {
                features.add("linked VALUE");
            }
            if (calculation.copies(cell).stream().anyMatch(copy -> calculation.rowsIn(source, copy).findAny().isEmpty())) {
                features.add("no row");
            }
            if (calculation.rowsIn(source, Map.of()).anyMatch(row -> !isShown(cell, source, row))) {
                features.add("unmatched");
            }
        }
    }

    private static Kind kind(CrossReport report) {
        return report.report().kind();
    }

    private static List<String> groups(Kind kind, List<String> anchors) {
        return anchors.stream().filter(anchor -> kind.bound().get(anchor).content() == Content.GROUP).toList();
    }

    /** @param attempts how many formulas to try; one that cannot be saved is left out */
    public static CrossReport next(Random random, int attempts) {
        while (true) {
            Builder builder = new Builder(random);
            Kind kind = builder.kind();
            if (kind.bound().isEmpty() || kind.bound().size() + kind.places().size() > Report.MAX_COMPARED) {
                continue;
            }
            try {
                Templates.validate(new Report(kind).template(), DATASETS);
            } catch (ApiException refused) {
                // Too many queries; what is wrong with anything else would be a mistake here.
                if (refused.code() != ErrorCode.REPORT_TOO_LARGE) {
                    throw refused;
                }
                continue;
            }
            Map<Long, List<Object[]>> rows = rows(random.nextInt(20));
            Map<Integer, List<Object[]>> bySource = new HashMap<>();
            Set<Integer> shifted = new HashSet<>();
            builder.filters.forEach((source, filters) -> {
                bySource.put(source, rows.get((long) DATASET_OF.get(source)).stream()
                        .filter(row -> filters.stream().allMatch(filter -> filter.rows.test(row))).toList());
                if (filters.stream().anyMatch(Filter::shifted)) {
                    shifted.add(source);
                }
            });
            Report report = RandomFormulas.report(random, kind, DATASETS, attempts);
            return new CrossReport(report, builder.request, rows, new Calculation(report, bySource), shifted);
        }
    }

    // ---- the data ------------------------------------------------------------------------------------

    /** By dataset. Each has groups that others do not have, and empty ones; sometimes the last one has no rows at all. */
    private static Map<Long, List<Object[]>> rows(int seed) {
        Random random = new Random(seed);
        return Map.of(1L, orders(random, 30, "A", "B", "C", "D"), 2L, regions(random, "A", "B", "C", "E", null), 3L,
                seed % 10 == 0 ? List.of() : orders(random, 20, "A", "B", "D", "F"));
    }

    private static List<Object[]> orders(Random random, int count, String... regions) {
        List<Object[]> rows = new ArrayList<>();
        for (long id = 1; id <= count; id++) {
            rows.add(row(random, id, random.nextInt(8) == 0 ? null : regions[random.nextInt(regions.length)]));
        }
        return rows;
    }

    /** One row each. */
    private static List<Object[]> regions(Random random, String... regions) {
        List<Object[]> rows = new ArrayList<>();
        for (String region : regions) {
            rows.add(row(random, rows.size() + 1L, region));
        }
        return rows;
    }

    private static Object[] row(Random random, long id, String region) {
        Object[] row = new Object[AMOUNT + 1];
        row[RandomFormulas.ID] = id;
        row[DAY] = random.nextInt(12) == 0 ? null : DAYS.get(random.nextInt(DAYS.size()));
        row[DUE] = random.nextInt(6) == 0 ? null : DAYS.get(random.nextInt(DAYS.size()));
        row[REGION] = region;
        row[CITY] = random.nextInt(10) == 0 ? null : List.of("A", "K", "L", "M").get(random.nextInt(4));
        row[LEVEL] = random.nextInt(8) == 0 ? null : (Object) (long) random.nextInt(4);
        row[CUSTOMER] = "p" + random.nextInt(5);
        row[RATE] = region == null ? new BigDecimal("0.5") : "B".equals(region) ? null
                : new BigDecimal("0.1").multiply(BigDecimal.valueOf(region.charAt(0) - 'A' + 1));
        row[QUANTITY] = random.nextInt(5) == 0 ? null : (Object) (long) (random.nextInt(9) - 2);
        row[AMOUNT] = "D".equals(region) || random.nextInt(4) == 0 ? null
                : BigDecimal.valueOf(random.nextInt(200_000) - 40_000, 2);
        return row;
    }

    private static DatasetLookup.Dataset dataset(long id, long datasource) {
        Map<Integer, DataType> types = new TreeMap<>(Map.of(RandomFormulas.ID, DataType.INTEGER, DAY, DataType.DATE, DUE,
                DataType.DATE, REGION, DataType.STRING, CITY, DataType.STRING, LEVEL, DataType.INTEGER, CUSTOMER,
                DataType.STRING, RATE, DataType.DECIMAL, QUANTITY, DataType.INTEGER, AMOUNT, DataType.DECIMAL));
        return new DatasetLookup.Dataset(id, datasource, DatasetKind.TABLE, "sample", "t" + id, null, types.entrySet()
                .stream().map(entry -> new DatasetLookup.Field(FIELDS_PER_DATASET * id + entry.getKey(),
                        "f" + entry.getKey(), entry.getKey(), entry.getValue(), false, "f" + entry.getKey(),
                        entry.getValue().isNumeric() ? FieldRole.MEASURE : FieldRole.DIMENSION, null, false)).toList());
    }

    // ---- the templates -------------------------------------------------------------------------------

    /**
     * Rows 1 and 2 have the groups to the right. Below, one row for the innermost of the groups down, one for the totals of
     * each group around it, and one of everything; then perhaps a row for another group. The columns likewise. All parents
     * are written out, so it is known what repeats a cell.
     */
    private static final class Builder {

        private final Random random;
        private final List<Integer> sources = new ArrayList<>();
        private final Map<String, Bound> bound = new LinkedHashMap<>();
        private final Map<String, List<String>> down = new LinkedHashMap<>();
        private final Map<String, List<String>> right = new LinkedHashMap<>();
        private final Map<Integer, Map<String, Integer>> links = new HashMap<>();
        private final List<String> places = new ArrayList<>();
        private final Map<Integer, List<Filter>> filters = new HashMap<>();
        private final Map<String, JsonNode> request = new HashMap<>();
        private final ObjectNode template = Templates.json("{'templateVersion':1,'parameters':[],'sources':[],'cells':[]}");

        Builder(Random random) {
            this.random = random;
            sources.addAll(List.of(1, 2, 3, 4));
            for (int removed = random.nextInt(4) == 0 ? 2 : 1; removed > 0; removed--) {
                sources.remove(random.nextInt(sources.size()));
            }
        }

        Kind kind() {
            addGrid();
            for (int source : sources) {
                links.put(source, new TreeMap<>());
                filters.put(source, new ArrayList<>());
                template.withArray("sources").add(Templates.json("{'id':'s" + source + "','name':'n" + source
                        + "','datasetId':" + DATASET_OF.get(source) + ",'filters':[],'links':[]}"));
            }
            bound.forEach((cell, group) -> {
                if (group.content() == Content.GROUP) {
                    sources.stream().filter(source -> source != group.source())
                            .forEach(source -> links.get(source).put(cell, linkedColumn(group.column())));
                }
            });
            links.forEach((source, columns) -> columns.forEach((cell, column) -> sourceNode(source).withArray("links")
                    .addObject().put("fieldId", fieldId(source, column)).put("cellId", FormulaTemplates.id(cell))));
            addParameters();
            Kind kind = new Kind(this::template, down, right, bound, links, places);
            bound.forEach((cell, content) -> template.withArray("cells").add(cell(kind, cell, content(content))));
            return kind;
        }

        private void addGrid() {
            Set<List<Object>> grouped = new HashSet<>();
            int groupsRight = Math.max(0, random.nextInt(5) - 2);
            List<String> chainRight = new ArrayList<>();
            for (int row = 1; row <= groupsRight; row++) {
                chainRight.add("D" + row);
                bound.put("D" + row, group(grouped));
            }
            char column = 'D';
            List<List<Character>> columns = new ArrayList<>();
            for (int depth = groupsRight; depth >= 0; depth--) {
                List<Character> ofDepth = new ArrayList<>();
                for (int count = 3 + random.nextInt(2); count > 0; count--) {
                    right.put(String.valueOf(column), List.copyOf(chainRight.subList(0, depth)));
                    ofDepth.add(column++);
                }
                columns.add(ofDepth);
            }
            template.put("columnCount", column - 'A');

            List<String> chainDown = new ArrayList<>();
            int row = 3;
            for (int groups = random.nextInt(3); groups > 0; groups--) {
                chainDown.add((char) ('A' + chainDown.size()) + "" + row);
                bound.put(chainDown.getLast(), group(grouped));
            }
            boolean detail = chainDown.isEmpty() ? random.nextInt(3) > 0 : random.nextInt(3) == 0;
            if (detail) {
                chainDown.add((char) ('A' + chainDown.size()) + "" + row);
                bound.put(chainDown.getLast(), new Bound(source(), Content.DETAIL, RandomFormulas.ID, null));
            }
            Map<Character, Bound> measures = new HashMap<>();
            columns.forEach(ofDepth -> ofDepth.forEach(name -> {
                if (random.nextInt(5) > 1) {
                    measures.put(name, measure());
                }
            }));
            for (int depth = chainDown.size(); depth >= 0; depth--) {
                addRow(row++, chainDown.subList(0, depth), measures);
            }
            if (random.nextInt(4) == 0) {
                bound.put("A" + row, group(grouped));
                addRow(row, List.of("A" + row), measures);
                row++;
            }
            template.put("rowCount", row - 1);
        }

        /** A column has the same measure all the way down, mostly; the rest is for formulas. */
        private void addRow(int row, List<String> anchors, Map<Character, Bound> measures) {
            down.put(String.valueOf(row), List.copyOf(anchors));
            Bound detail = anchors.isEmpty() ? null : bound.get(anchors.getLast());
            boolean isDetail = detail != null && detail.content() == Content.DETAIL;
            right.forEach((column, outer) -> {
                Bound measure = measures.get(column.charAt(0));
                String cell = column + row;
                if (measure == null || random.nextInt(8) == 0 || isDetail && !outer.isEmpty()) {
                    places.add(cell);
                } else if (isDetail) {
                    bound.put(cell, new Bound(detail.source(), Content.VALUE,
                            pick(QUANTITY, QUANTITY, AMOUNT, AMOUNT, RATE, DUE, CUSTOMER), null));
                } else if (measure.content() == Content.VALUE && random.nextInt(8) > 0 && Stream.concat(anchors.stream(),
                        outer.stream()).noneMatch(anchor -> bound.get(anchor).column() == REGION)) {
                    // It would have several values.
                    bound.put(cell, new Bound(measure.source(), Content.SUM, RATE, null));
                } else {
                    bound.put(cell, measure);
                }
            });
        }

        private Bound measure() {
            return switch (random.nextInt(12)) {
                case 0, 1, 2, 3 -> new Bound(source(), Content.SUM, AMOUNT, null);
                case 4, 5 -> new Bound(source(), Content.SUM, QUANTITY, null);
                case 6, 7 -> new Bound(source(), Content.COUNT, pick(RandomFormulas.ID, AMOUNT), null);
                case 8 -> new Bound(source(), Content.COUNT_DISTINCT, CUSTOMER, null);
                case 9 -> new Bound(source(), pick(Content.MIN, Content.MAX), pick(AMOUNT, DAY), null);
                default -> new Bound(source(), Content.VALUE, RATE, null);
            };
        }

        /** Never twice the same. */
        private Bound group(Set<List<Object>> grouped) {
            while (true) {
                int column = pick(REGION, REGION, REGION, CITY, CITY, LEVEL, DAY, DAY, DAY, DUE);
                TimeGrain grain = column != DAY && column != DUE ? null : pick(TimeGrain.MONTH, TimeGrain.MONTH,
                        TimeGrain.QUARTER, TimeGrain.QUARTER, TimeGrain.YEAR, TimeGrain.WEEK, TimeGrain.DAY);
                if (grouped.add(Arrays.asList(column, grain))) {
                    return new Bound(source(), Content.GROUP, column, grain);
                }
            }
        }

        private int linkedColumn(int column) {
            return random.nextInt(8) > 0 ? column : switch (column) {
                case REGION -> CITY;
                case CITY -> REGION;
                case DAY -> DUE;
                case DUE -> DAY;
                default -> QUANTITY;
            };
        }

        private int source() {
            return sources.get(random.nextInt(sources.size()));
        }

        @SafeVarargs
        private <T> T pick(T... choices) {
            return choices[random.nextInt(choices.length)];
        }

        // ---- parameters ------------------------------------------------------------------------------

        /** What a row has to be like is worked out from the date of the row, not from that of the parameter. */
        private void addParameters() {
            if (random.nextInt(3) == 0) {
                YearMonth month = pick(MONTHS.toArray(YearMonth[]::new));
                boolean given = give("p-month", "MONTH", "'" + month + "'");
                for (int source : filteredSources()) {
                    String operator = pick("BETWEEN", "BETWEEN", "GTE", "LTE", "GT", "LT");
                    boolean years = random.nextInt(4) == 0;
                    int amount = years ? pick(-1, 0) : pick(-3, -1, -1, 0, 0, 1, 2);
                    int months = years ? 12 * amount : amount;
                    addFilter(source, given, DAY, operator, "p-month", years ? "YEAR" : "MONTH", amount, row -> {
                        int compared = YearMonth.from((LocalDate) row[DAY]).minusMonths(months).compareTo(month);
                        return switch (operator) {
                            case "GTE" -> compared >= 0;
                            case "LTE" -> compared <= 0;
                            case "GT" -> compared > 0;
                            case "LT" -> compared < 0;
                            default -> compared == 0;
                        };
                    });
                }
            }
            if (random.nextInt(3) == 0) {
                // Whole months, or days that every month has.
                boolean whole = random.nextBoolean();
                YearMonth first = pick(YearMonth.parse("2024-12"), YearMonth.parse("2025-01"), YearMonth.parse("2025-02"));
                YearMonth last = first.plusMonths(1 + random.nextInt(4));
                LocalDate start = first.atDay(whole ? 1 : 2 + random.nextInt(20));
                LocalDate end = whole ? last.atEndOfMonth() : last.atDay(1 + random.nextInt(27));
                boolean given = give("p-range", "DATE_RANGE", "['" + start + "','" + end + "']");
                for (int source : filteredSources()) {
                    boolean days = random.nextInt(3) == 0;
                    int amount = days ? pick(-31, -1, 1, 30) : pick(-2, -1, -1, 0, 1);
                    addFilter(source, given, DAY, "BETWEEN", "p-range", days ? "DAY" : "MONTH", amount, row -> {
                        LocalDate day = (LocalDate) row[DAY];
                        if (days) {
                            return !day.minusDays(amount).isBefore(start) && !day.minusDays(amount).isAfter(end);
                        }
                        YearMonth month = YearMonth.from(day).minusMonths(amount);
                        return (month.isAfter(first) || month.equals(first) && day.getDayOfMonth() >= start.getDayOfMonth())
                                && (month.isBefore(last) || month.equals(last)
                                        && (whole || day.getDayOfMonth() <= end.getDayOfMonth()));
                    });
                }
            }
            if (random.nextInt(4) == 0) {
                boolean given = give("p-regions", "MULTI_SELECT", "['A','B','D','E']");
                for (int source : filteredSources()) {
                    addFilter(source, given, REGION, "IN", "p-regions", null, 0,
                            row -> List.of("A", "B", "D", "E").contains(row[REGION]));
                }
            }
        }

        /** In the request, by its default, or not at all. */
        private boolean give(String id, String type, String value) {
            int way = random.nextInt(8);
            ObjectNode parameter = Templates.json("{'id':'" + id + "','name':'" + id + "','type':'" + type
                    + "','required':false}");
            if (type.equals("MULTI_SELECT")) {
                parameter.put("valueType", "STRING");
            }
            JsonNode json = Templates.json("{'value':" + value + "}").get("value");
            if (way < 2) {
                parameter.putObject("defaultValue").put("mode", "FIXED").set("value", json);
            } else if (way < 7) {
                request.put(id, json);
            }
            template.withArray("parameters").add(parameter);
            return way < 7;
        }

        private List<Integer> filteredSources() {
            return sources.stream().filter(source -> random.nextInt(3) > 0).toList();
        }

        /** @param passes for a row with a value in the column */
        private void addFilter(int source, boolean given, int column, String operator, String parameter, String unit,
                int amount, Predicate<Object[]> passes) {
            ObjectNode filter = sourceNode(source).withArray("filters").addObject().put("fieldId", fieldId(source, column))
                    .put("operator", operator).put("parameterId", parameter);
            if (unit != null && amount != 0) {
                filter.putObject("dateOffset").put("unit", unit).put("amount", amount);
            }
            if (given) {
                filters.get(source).add(new Filter(row -> row[column] != null && passes.test(row), amount != 0));
            }
        }

        // ---- as JSON ---------------------------------------------------------------------------------

        private ObjectNode sourceNode(int source) {
            return (ObjectNode) template.get("sources").get(sources.indexOf(source));
        }

        private static long fieldId(int source, int column) {
            return (long) FIELDS_PER_DATASET * DATASET_OF.get(source) + column;
        }

        private static ObjectNode content(Bound bound) {
            ObjectNode content = Templates.json("{}");
            content.put("type", switch (bound.content()) {
                case GROUP, DETAIL, VALUE -> bound.content().name();
                default -> "AGGREGATE";
            });
            content.put("sourceId", "s" + bound.source()).put("fieldId", fieldId(bound.source(), bound.column()));
            switch (bound.content()) {
                case GROUP -> {
                    if (bound.grain() != null) {
                        content.put("timeGrain", bound.grain().name());
                    }
                }
                case DETAIL -> content.putArray("sorts").addObject()
                        .put("fieldId", fieldId(bound.source(), RandomFormulas.ID)).put("direction", "ASC");
                case VALUE -> { }
                default -> content.put("aggregation", bound.content().name());
            }
            return content;
        }

        private static ObjectNode cell(Kind kind, String cell, ObjectNode content) {
            ObjectNode json = Templates.json("{}");
            json.put("id", FormulaTemplates.id(cell)).put("row", Integer.parseInt(cell.substring(1)))
                    .put("column", cell.charAt(0) - 'A' + 1);
            addParent(json, "leftParent", kind.down(cell), cell);
            addParent(json, "upParent", kind.right(cell), cell);
            if (kind.anchors(cell).contains(cell)) {
                json.put("expand", kind.down(cell).isEmpty() ? "RIGHT" : "DOWN");
            }
            json.set("content", content);
            return json;
        }

        private static void addParent(ObjectNode json, String side, List<String> anchors, String cell) {
            List<String> around = anchors.stream().filter(anchor -> !anchor.equals(cell)).toList();
            ObjectNode parent = json.putObject(side);
            if (around.isEmpty()) {
                parent.put("mode", "NONE");
            } else {
                parent.put("mode", "CELL").put("cellId", FormulaTemplates.id(around.getLast()));
            }
        }

        private ObjectNode template(String... formulas) {
            ObjectNode copy = template.deepCopy();
            Kind kind = new Kind(null, down, right, bound, links, places);
            for (int i = 0; i < formulas.length; i += 2) {
                ((ArrayNode) copy.get("cells")).add(cell(kind, formulas[i], Templates.json("{'type':'FORMULA'}")
                        .put("expression", FormulaTemplates.expression(formulas[i + 1]))));
            }
            return copy;
        }
    }
}
