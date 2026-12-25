package org.aibi.query.ir;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.aibi.common.type.DataType;
import org.aibi.query.request.FilterProblem;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.spec.ChartSpecErrorReason;
import org.aibi.query.spec.ChartSpecParser;
import org.aibi.query.spec.SpecValidator;
import org.aibi.query.spi.DatasetLookup;

/**
 * The filters of a report's source (架构 §2.6.7 step 2). They follow the rules of a chart's (openapi.yaml
 * {@code ReportFilter}), which is why operators and values are left to {@link SpecValidator}.
 */
public final class ReportFilters {

    private ReportFilters() {
    }

    /**
     * Checks filters against the fields of their dataset.
     *
     * @return empty when all of them are fine. First, for more than {@link SpecValidator#MAX_FILTERS}, one
     *         {@code VALUE_COUNT} about the list itself (R17); then at most one problem per filter, however many there
     *         are: the first by R4, R8, R9, R10, R17 and R18, in the order of the filters
     */
    public static List<FilterProblem> check(Collection<DatasetLookup.Field> fields, List<ReportQuery.Filter> filters) {
        Map<Long, DatasetLookup.Field> fieldsById = byId(fields);
        List<FilterProblem> problems = new ArrayList<>();
        if (filters.size() > SpecValidator.MAX_FILTERS) {
            problems.add(new FilterProblem(null, listPath(filters.getFirst()), ChartSpecErrorReason.VALUE_COUNT,
                    "筛选条件最多 " + SpecValidator.MAX_FILTERS + " 个"));
        }
        for (int i = 0; i < filters.size(); i++) {
            ReportQuery.Filter filter = filters.get(i);
            check(i, filter, fieldsById.get(filter.fieldId())).ifPresent(problems::add);
        }
        return List.copyOf(problems);
    }

    /**
     * The WHERE of filters that {@link #check} finds nothing wrong with.
     *
     * @throws IllegalStateException when it does: whoever makes the request has to check them first
     */
    public static Condition condition(Collection<DatasetLookup.Field> fields, List<ReportQuery.Filter> filters) {
        List<FilterProblem> problems = check(fields, filters);
        if (!problems.isEmpty()) {
            throw new IllegalStateException("unchecked report filter: " + problems.getFirst());
        }
        Map<Long, DatasetLookup.Field> fieldsById = byId(fields);
        List<Condition> conditions = filters.stream()
                .map(f -> SpecToIr.toCondition(fieldsById.get(f.fieldId()), f.operator(), values(f))).toList();
        return conditions.size() == 1 ? conditions.getFirst() : new Condition.And(conditions);
    }

    static Map<Long, DatasetLookup.Field> byId(Collection<DatasetLookup.Field> fields) {
        return fields.stream().collect(Collectors.toMap(DatasetLookup.Field::id, Function.identity()));
    }

    /** Of the list a filter is in: its path without the position at the end. */
    private static String listPath(ReportQuery.Filter filter) {
        return filter.path().replaceFirst("\\[\\d+]$", "");
    }

    private static Optional<FilterProblem> check(int index, ReportQuery.Filter filter, DatasetLookup.Field field) {
        if (field == null) {
            return Optional.of(new FilterProblem(index, filter.path() + ".fieldId",
                    ChartSpecErrorReason.FIELD_NOT_FOUND, "筛选条件的字段不属于该数据集"));
        }
        // A chart has no reason of its own for this and says OPERATOR_NOT_ALLOWED; for a report no field may be UNKNOWN.
        if (field.dataType() == DataType.UNKNOWN) {
            return Optional.of(new FilterProblem(index, filter.path() + ".fieldId",
                    ChartSpecErrorReason.FIELD_TYPE_UNSUPPORTED, "不支持用未知类型的字段筛选"));
        }
        return SpecValidator.checkSingleFilter(field.dataType(), filter.operator(), values(filter))
                .map(v -> new FilterProblem(index, filter.path() + part(v), v.reason(), v.message()));
    }

    /** The values as {@link SpecValidator} knows them, {@code null} for what is no scalar or an unusable number. */
    private static List<Object> values(ReportQuery.Filter filter) {
        List<Object> values = new ArrayList<>(filter.values().size());
        filter.values().forEach(v -> values.add(ChartSpecParser.parseScalar(v)));
        return values;
    }

    /** The same places a chart spec's errors point to. */
    private static String part(SpecValidator.FilterViolation violation) {
        if (violation.reason() == ChartSpecErrorReason.OPERATOR_NOT_ALLOWED) {
            return ".operator";
        }
        return violation.valueIndex() == null ? ".values" : ".values[" + violation.valueIndex() + "]";
    }
}
