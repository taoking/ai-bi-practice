package org.aibi.report.render;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.LongFunction;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.time.ServerTimeZone;
import org.aibi.export.ExcelExporter;
import org.aibi.query.QueryService;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.request.ReportSourcesQuery;
import org.aibi.query.request.ReportTimeBudget;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.ReportRows;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.result.ValueNotUniqueDetails;
import org.aibi.query.spec.SortDirection;
import org.aibi.report.ReportProperties;

import tools.jackson.databind.JsonNode;

/**
 * Answers the queries of a report as {@code QueryService} does, but from raw rows in memory; everything after them is the
 * real thing. The rows of a dataset are in the order of its details, and the column of a field is the last digits of its ID.
 */
final class MemoryQueries {

    private final LongFunction<List<Object[]>> rows;
    private final int fieldsPerDataset;

    /**
     * @param rows             by dataset
     * @param fieldsPerDataset a field ID is this × the dataset ID + the column
     */
    MemoryQueries(LongFunction<List<Object[]>> rows, int fieldsPerDataset) {
        this.rows = rows;
        this.fieldsPerDataset = fieldsPerDataset;
    }

    ReportRenderer renderer() {
        QueryService queryService = mock(QueryService.class, withSettings().stubOnly());
        when(queryService.reportTimeBudget()).thenAnswer(call -> new ReportTimeBudget(Duration.ofSeconds(30)));
        when(queryService.runReport(any(ReportSourcesQuery.class), any()))
                .thenAnswer(call -> answer((ReportSourcesQuery) call.getArgument(0)));
        return new ReportRenderer(queryService, new ReportSlots(1, 1, 5), new ReportProperties(100_000, 1, 1),
                Clock.fixed(Instant.EPOCH, ZoneOffset.UTC), new ServerTimeZone(ZoneId.of("UTC")),
                mock(ExcelExporter.class));
    }

    private Map<String, ReportRows> answer(ReportSourcesQuery query) {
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

    private ReportRows answer(ReportQuery query) {
        List<Object[]> all = rows.apply(query.datasetId()).stream()
                .filter(row -> query.filters().stream().allMatch(filter -> passes(filter, row))).toList();
        Map<String, ReportQuery.Group> groups = new HashMap<>();
        Map<String, Object[]> values = new HashMap<>();
        for (ReportQuery.Group group : query.groups()) {
            groups.put(group.key(), group);
            Set<Object> found = new LinkedHashSet<>();
            all.forEach(row -> found.add(group(group, row)));
            values.put(group.key(), found.stream().sorted(Comparator.nullsLast(
                    group.direction() == SortDirection.ASC ? NATURAL : NATURAL.reversed())).toArray());
        }
        List<ReportRows.LevelRows> levels = new ArrayList<>();
        for (ReportQuery.Level level : query.levels()) {
            Map<int[], List<Object[]>> byNumbers = new TreeMap<>(Arrays::compare);
            for (Object[] row : all) {
                byNumbers.computeIfAbsent(level.groupKeys().stream().mapToInt(key -> 1 + Arrays.asList(values.get(key))
                        .indexOf(group(groups.get(key), row))).toArray(), ignored -> new ArrayList<>()).add(row);
            }
            List<ReportRows.Row> levelRows = new ArrayList<>();
            byNumbers.forEach((numbers, group) -> {
                switch (level) {
                    case ReportQuery.Aggregates aggregates -> levelRows.add(new ReportRows.Row(numbers,
                            aggregates.measures().stream().map(measure -> aggregate(measure.aggregation(),
                                    column(measure.fieldId()), group)).toArray()));
                    case ReportQuery.Detail detail -> group.forEach(row -> levelRows.add(new ReportRows.Row(numbers,
                            detail.columns().stream().map(column -> row[column(column.fieldId())]).toArray())));
                    case ReportQuery.UniqueValue value -> {
                        Set<Object> distinct = new LinkedHashSet<>();
                        group.forEach(row -> distinct.add(row[column(value.fieldId())]));
                        if (distinct.size() > 1 && !value.markNotUnique()) {
                            throw new ApiException(ErrorCode.REPORT_DATA_INVALID, null,
                                    new ValueNotUniqueDetails(value.key()));
                        }
                        levelRows.add(distinct.size() > 1 ? new ReportRows.Row(numbers, new Object[0], true)
                                : new ReportRows.Row(numbers, distinct.toArray()));
                    }
                }
            });
            levels.add(new ReportRows.LevelRows(level.groupKeys(), levelRows));
        }
        return new ReportRows(levels, values);
    }

    private int column(long fieldId) {
        return (int) (fieldId % fieldsPerDataset);
    }

    private Object group(ReportQuery.Group group, Object[] row) {
        Object value = row[column(group.fieldId())];
        return value == null || group.grain() == null ? value : startOf(group.grain(), (LocalDate) value);
    }

    private static LocalDate startOf(TimeGrain grain, LocalDate day) {
        return switch (grain) {
            case DAY -> day;
            case WEEK -> LocalDate.EPOCH.minusDays(3).plusWeeks(
                    Math.floorDiv(ChronoUnit.DAYS.between(LocalDate.EPOCH.minusDays(3), day), 7L));
            case MONTH -> day.withDayOfMonth(1);
            case QUARTER -> day.withDayOfMonth(1).minusMonths((day.getMonthValue() - 1) % 3);
            case YEAR -> day.withDayOfYear(1);
        };
    }

    private boolean passes(ReportQuery.Filter filter, Object[] row) {
        Object value = row[column(filter.fieldId())];
        if (value == null) {
            return false;
        }
        List<Integer> compared = filter.values().stream().map(JsonNode::asString)
                .map(text -> value instanceof LocalDate day ? day.compareTo(LocalDate.parse(text))
                        : ((String) value).compareTo(text)).toList();
        return switch (filter.operator()) {
            case BETWEEN -> compared.get(0) >= 0 && compared.get(1) <= 0;
            case GTE -> compared.getFirst() >= 0;
            case GT -> compared.getFirst() > 0;
            case LTE -> compared.getFirst() <= 0;
            case LT -> compared.getFirst() < 0;
            case IN -> compared.contains(0);
            default -> throw new UnsupportedOperationException(filter.toString());
        };
    }

    @SuppressWarnings("unchecked")
    private static final Comparator<Object> NATURAL = (one, other) -> ((Comparable<Object>) one).compareTo(other);

    static Object aggregate(Aggregation aggregation, int column, List<Object[]> rows) {
        Collection<Object> values = rows.stream().map(row -> row[column]).filter(Objects::nonNull).toList();
        return switch (aggregation) {
            case COUNT -> (long) values.size();
            case COUNT_DISTINCT -> values.stream().distinct().count();
            case SUM -> values.stream().reduce((one, other) -> one instanceof Long integer
                    ? (Object) (integer + (Long) other) : ((BigDecimal) one).add((BigDecimal) other)).orElse(null);
            case MIN -> values.stream().min(NATURAL).orElse(null);
            case MAX -> values.stream().max(NATURAL).orElse(null);
            case AVG -> throw new UnsupportedOperationException(aggregation.name());
        };
    }
}
