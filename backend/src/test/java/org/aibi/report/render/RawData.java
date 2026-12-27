package org.aibi.report.render;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.ValueNotUniqueDetails;
import org.aibi.query.spec.SortDirection;
import org.aibi.report.template.Parents;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTemplate.Bound;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Group;

/**
 * What the queries of a template on dataset 1 of the samples give for some raw rows, looked up in the rows each time. The
 * column of a row is that of the field ID − 100.
 */
final class RawData implements LayoutData {

    private final Map<String, Cell> cells = new HashMap<>();
    private final Parents parents;
    private final List<Object[]> rows;
    /** By cell ID; number {@code n} is at {@code n - 1}. */
    private final Map<String, List<Object>> groupValues = new HashMap<>();

    /** @param rows in the order of the details */
    RawData(ReportTemplate template, Parents parents, List<Object[]> rows) {
        this.parents = parents;
        this.rows = rows;
        for (Cell cell : template.cells()) {
            cells.put(cell.id(), cell);
            if (cell.content() instanceof Group group) {
                Comparator<Object> order = (one, other) -> one instanceof LocalDate date
                        ? date.compareTo((LocalDate) other) : ((String) one).compareTo((String) other);
                List<Object> values = new ArrayList<>(rows.stream().map(row -> value(group, row)).distinct().toList());
                values.sort(Comparator.nullsLast(group.direction() == SortDirection.DESC ? order.reversed() : order));
                groupValues.put(cell.id(), values);
            }
        }
    }

    private static Object value(Bound bound, Object[] row) {
        Object value = row[(int) (bound.fieldId() - 100)];
        if (value == null || !(bound instanceof Group group) || group.timeGrain() == null) {
            return value;
        }
        LocalDate day = value instanceof LocalDateTime time ? time.toLocalDate() : (LocalDate) value;
        return switch (group.timeGrain()) {
            case DAY -> day;
            case WEEK -> day.minusDays(day.getDayOfWeek().getValue() - 1);
            case MONTH -> day.withDayOfMonth(1);
            case QUARTER -> LocalDate.of(day.getYear(), (day.getMonthValue() + 2) / 3 * 3 - 2, 1);
            case YEAR -> day.withDayOfYear(1);
        };
    }

    /** Those with these values of the first group anchors of the cell. */
    private List<Object[]> rows(String cellId, int[] numbers) {
        List<Cell> groups = parents.anchors(cellId).stream().filter(cell -> cell.content() instanceof Group).toList();
        return rows.stream().filter(row -> {
            for (int i = 0; i < numbers.length; i++) {
                if (number(groups.get(i), row) != numbers[i]) {
                    return false;
                }
            }
            return true;
        }).toList();
    }

    private int number(Cell group, Object[] row) {
        return groupValues.get(group.id()).indexOf(value((Bound) group.content(), row)) + 1;
    }

    @Override
    public int[] groupChildren(String groupCellId, int[] parentGroupNumbers) {
        return rows(groupCellId, parentGroupNumbers).stream().mapToInt(row -> number(cells.get(groupCellId), row))
                .distinct().sorted().toArray();
    }

    @Override
    public Object groupValue(String groupCellId, int groupNumber) {
        return groupValues.get(groupCellId).get(groupNumber - 1);
    }

    @Override
    public List<Object[]> detailRows(String detailCellId, int[] parentGroupNumbers) {
        return rows(detailCellId, parentGroupNumbers);
    }

    @Override
    public Object detailColumnValue(String detailCellId, Object[] detailRow, String cellId) {
        return value((Bound) cells.get(cellId).content(), detailRow);
    }

    @Override
    public Object aggregateValue(String aggCellId, Aggregation aggregation, int[] groupNumbers) {
        Bound bound = (Bound) cells.get(aggCellId).content();
        Collection<Object> values = rows(aggCellId, groupNumbers).stream().map(row -> value(bound, row))
                .filter(Objects::nonNull).toList();
        return switch (aggregation) {
            case COUNT -> (long) values.size();
            case COUNT_DISTINCT -> values.stream().distinct().count();
            case SUM -> values.stream().reduce((one, other) -> one instanceof Long integer
                    ? (Object) (integer + (Long) other) : ((BigDecimal) one).add((BigDecimal) other)).orElse(null);
            case MAX -> values.stream().map(BigDecimal.class::cast).max(Comparator.naturalOrder()).orElse(null);
            case AVG, MIN -> throw new UnsupportedOperationException(aggregation.name());
        };
    }

    @Override
    public Object uniqueValue(String valueCellId, int[] groupNumbers) {
        List<Object> values = rows(valueCellId, groupNumbers).stream()
                .map(row -> value((Bound) cells.get(valueCellId).content(), row)).distinct().toList();
        if (values.size() > 1) {
            throw new ApiException(ErrorCode.REPORT_DATA_INVALID, null, new ValueNotUniqueDetails(valueCellId));
        }
        return values.isEmpty() ? null : values.getFirst();
    }
}
