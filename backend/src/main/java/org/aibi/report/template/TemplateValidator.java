package org.aibi.report.template;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import org.aibi.common.type.DataType;
import org.aibi.query.QueryService;
import org.aibi.query.request.FilterProblem;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.spec.ChartSpecErrorReason;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.template.Parents.Block;
import org.aibi.report.template.ReportTemplate.Aggregate;
import org.aibi.report.template.ReportTemplate.Bound;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Content;
import org.aibi.report.template.ReportTemplate.DateOffsetUnit;
import org.aibi.report.template.ReportTemplate.Detail;
import org.aibi.report.template.ReportTemplate.Expand;
import org.aibi.report.template.ReportTemplate.Filter;
import org.aibi.report.template.ReportTemplate.FixedDefault;
import org.aibi.report.template.ReportTemplate.Group;
import org.aibi.report.template.ReportTemplate.OptionSource;
import org.aibi.report.template.ReportTemplate.Parameter;
import org.aibi.report.template.ReportTemplate.ParameterType;
import org.aibi.report.template.ReportTemplate.ParameterValueType;
import org.aibi.report.template.ReportTemplate.RelativeDefault;
import org.aibi.report.template.ReportTemplate.RelativePreset;
import org.aibi.report.template.ReportTemplate.Sort;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTooLargeDetails.Limit;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.BooleanNode;
import tools.jackson.databind.node.DecimalNode;
import tools.jackson.databind.node.LongNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.StringNode;

/**
 * Steps 4 to 7 of the template checks (openapi {@code ReportTemplate}, CR-008 §3.4, 架构 §2.15.1), run after the
 * datasets are known to exist and be usable. A step stops as soon as it finds any problem: at most one per cell,
 * parameter and source/filter problems first, cell problems ordered by row and column.
 */
public final class TemplateValidator {

    /** Maximum number of SQL queries one report may execute (openapi {@code ReportTooLargeDetails.QUERIES}). */
    public static final int MAX_QUERIES = 30;
    private static final int MAX_FILTERS = 20;
    private static final int MAX_MULTI_VALUES = 1000;
    private static final int MAX_STRING_LENGTH = 1000;
    private static final Pattern DATE_PATTERN = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final Pattern MONTH_PATTERN = Pattern.compile("\\d{4}-\\d{2}");
    private static final DateTimeFormatter STRICT_DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter STRICT_MONTH = DateTimeFormatter.ofPattern("uuuu-MM")
            .withResolverStyle(ResolverStyle.STRICT);

    private TemplateValidator() {
    }

    /**
     * Validates a template whose cells are already in their path order (e.g. a stored normal form or a direct test).
     *
     * @return resolved parents, anchors and blocks
     * @throws org.aibi.common.error.ApiException 422 {@code REPORT_INVALID} or {@code REPORT_TOO_LARGE}
     */
    public static Parents validate(ReportTemplate template, Map<Long, DatasetLookup.Dataset> datasets) {
        Map<String, Integer> indices = new HashMap<>(template.cells().size() * 2);
        for (int i = 0; i < template.cells().size(); i++) {
            indices.put(template.cells().get(i).id(), i);
        }
        return validate(template, datasets, indices);
    }

    /**
     * Validates a normalized template while reporting cell {@code path}s using their indices before normalization.
     *
     * @param originalCellIndices cell ID → index in {@code cells[]} as sent by the client
     * @return resolved parents, anchors and blocks
     * @throws org.aibi.common.error.ApiException 422 {@code REPORT_INVALID} or {@code REPORT_TOO_LARGE}
     */
    public static Parents validate(ReportTemplate template, Map<Long, DatasetLookup.Dataset> datasets,
            Map<String, Integer> originalCellIndices) {
        Objects.requireNonNull(template, "template");
        Objects.requireNonNull(datasets, "datasets");
        Objects.requireNonNull(originalCellIndices, "originalCellIndices");

        List<Cell> ordered = Parents.orderedCells(template);
        Map<String, Cell> cellsById = Parents.indexById(ordered);

        // Step 4: parameters, fields, aggregations, time grains, filters.
        checkStep4(template, ordered, datasets, originalCellIndices);

        // Step 5: expand direction, detail sort keys, parent direction, parent cycles, under DETAIL.
        Map<String, Cell> directParents = Parents.resolveDirectLeftParents(ordered, cellsById);
        checkStep5(ordered, directParents, originalCellIndices);

        Parents parents = Parents.build(ordered, directParents);

        // Step 6: bound cells inside a block must have at least one anchor.
        checkStep6(ordered, parents, originalCellIndices);

        // Step 7: overlapping blocks, overlapping cells, and query count limit.
        checkStep7(template, ordered, parents, originalCellIndices);

        return parents;
    }

    /**
     * Fills in inferred {@code valueType} on {@code SINGLE_SELECT} / {@code MULTI_SELECT} parameters that omitted it
     * and configured an {@code optionSource}, using the already-validated dataset fields so stored templates and
     * {@code ReportParameterSummary} always carry the resolved value type.
     */
    public static ReportTemplate resolveParameterValueTypes(ReportTemplate template,
            Map<Long, DatasetLookup.Dataset> datasets) {
        if (template.parameters().isEmpty()) {
            return template;
        }
        boolean changed = false;
        List<Parameter> resolved = new ArrayList<>(template.parameters().size());
        for (Parameter param : template.parameters()) {
            if ((param.type() == ParameterType.SINGLE_SELECT || param.type() == ParameterType.MULTI_SELECT)
                    && param.valueType() == null) {
                ParameterValueType inferred = inferValueType(param, datasets);
                if (inferred != null) {
                    resolved.add(new Parameter(param.id(), param.name(), param.type(), inferred, param.required(),
                            param.optionSource(), param.defaultValue()));
                    changed = true;
                    continue;
                }
            }
            resolved.add(param);
        }
        return changed ? new ReportTemplate(template.templateVersion(), template.rowCount(), template.columnCount(),
                resolved, template.sources(), template.cells()) : template;
    }

    private static ParameterValueType inferValueType(Parameter param, Map<Long, DatasetLookup.Dataset> datasets) {
        if (param.optionSource() == null) {
            return ParameterValueType.STRING;
        }
        DatasetLookup.Dataset ds = datasets.get(param.optionSource().datasetId());
        if (ds == null) {
            return null;
        }
        for (DatasetLookup.Field f : ds.fields()) {
            if (f.id() == param.optionSource().fieldId()) {
                return toParameterValueType(f.dataType());
            }
        }
        return null;
    }

    /** Strictly parses {@code YYYY-MM-DD} in year range 0001..9999; returns {@code null} when invalid. */
    public static LocalDate parseStrictDate(String text) {
        if (text == null || !DATE_PATTERN.matcher(text).matches()) {
            return null;
        }
        try {
            LocalDate date = LocalDate.parse(text, STRICT_DATE);
            return date.getYear() >= 1 && date.getYear() <= 9999 ? date : null;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** Strictly parses {@code YYYY-MM} in year range 0001..9999; returns {@code null} when invalid. */
    public static YearMonth parseStrictMonth(String text) {
        if (text == null || !MONTH_PATTERN.matcher(text).matches()) {
            return null;
        }
        try {
            YearMonth ym = YearMonth.parse(text, STRICT_MONTH);
            return ym.getYear() >= 1 && ym.getYear() <= 9999 ? ym : null;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** Maps a dataset field {@link DataType} to a parameter scalar {@link ParameterValueType}, or {@code null}. */
    public static ParameterValueType toParameterValueType(DataType type) {
        return switch (type) {
            case STRING -> ParameterValueType.STRING;
            case INTEGER -> ParameterValueType.INTEGER;
            case DECIMAL -> ParameterValueType.DECIMAL;
            case BOOLEAN -> ParameterValueType.BOOLEAN;
            case DATE, DATETIME, UNKNOWN -> null;
        };
    }

    // ---- step 4 ------------------------------------------------------------------------------------

    private static void checkStep4(ReportTemplate template, List<Cell> ordered,
            Map<Long, DatasetLookup.Dataset> datasets, Map<String, Integer> originalIndices) {
        List<ReportProblem> problems = new ArrayList<>();

        // 1. Parameter checks (ordered by parameter index).
        Map<String, Parameter> paramsById = new LinkedHashMap<>(template.parameters().size() * 2);
        Map<String, ParameterValueType> effectiveValueTypes = new HashMap<>(template.parameters().size() * 2);
        for (int i = 0; i < template.parameters().size(); i++) {
            Parameter param = template.parameters().get(i);
            paramsById.put(param.id(), param);
            ParameterValueType resolvedType = checkParameterStep4(i, param, datasets, problems);
            if (resolvedType != null) {
                effectiveValueTypes.put(param.id(), resolvedType);
            }
        }

        // 2. Source-level filter checks, in source & filter path order.
        Map<String, Map<Long, DatasetLookup.Field>> fieldsBySource = new HashMap<>(template.sources().size() * 2);
        for (int i = 0; i < template.sources().size(); i++) {
            Source source = template.sources().get(i);
            DatasetLookup.Dataset dataset = requireDataset(datasets, source);
            Map<Long, DatasetLookup.Field> fieldMap = new HashMap<>(dataset.fields().size() * 2);
            for (DatasetLookup.Field field : dataset.fields()) {
                fieldMap.put(field.id(), field);
            }
            fieldsBySource.put(source.id(), fieldMap);

            checkSourceFiltersStep4(i, source, dataset, fieldMap, paramsById, effectiveValueTypes, problems);
        }

        // 3. Cell-level checks, ordered by row and column; at most one problem per cell.
        for (Cell cell : ordered) {
            if (!(cell.content() instanceof Bound bound)) {
                continue;
            }
            Map<Long, DatasetLookup.Field> fields = fieldsBySource.get(bound.sourceId());
            ReportProblem problem = checkBoundCellStep4(cell, bound, fields, cellPath(cell, originalIndices));
            if (problem != null) {
                problems.add(problem);
            }
        }

        if (!problems.isEmpty()) {
            throw ReportInvalidDetails.exception(problems);
        }
    }

    private static ParameterValueType checkParameterStep4(int index, Parameter param,
            Map<Long, DatasetLookup.Dataset> datasets, List<ReportProblem> problems) {
        String base = "parameters[" + index + "]";
        ParameterValueType effectiveType = null;
        boolean typeValid = true;

        if (param.type() == ParameterType.SINGLE_SELECT || param.type() == ParameterType.MULTI_SELECT) {
            if (param.type() == ParameterType.MULTI_SELECT && param.valueType() == ParameterValueType.BOOLEAN) {
                problems.add(ReportProblem.ofTemplate(base + ".valueType", ReportInvalidReason.PARAMETER_TYPE_MISMATCH,
                        "参数“" + param.name() + "”是多选参数，不支持布尔类型"));
                typeValid = false;
            }
            OptionSource optionSource = param.optionSource();
            if (optionSource != null) {
                DatasetLookup.Dataset ds = datasets.get(optionSource.datasetId());
                if (ds == null) {
                    throw new IllegalArgumentException(
                            "Missing dataset " + optionSource.datasetId() + " for parameter " + param.id());
                }
                DatasetLookup.Field field = ds.fields().stream()
                        .filter(f -> f.id() == optionSource.fieldId())
                        .findFirst().orElse(null);
                if (field == null) {
                    problems.add(ReportProblem.ofTemplate(base + ".optionSource.fieldId",
                            ReportInvalidReason.FIELD_NOT_FOUND,
                            "参数“" + param.name() + "”的候选值字段不属于该数据集，请重新选择"));
                    typeValid = false;
                } else if (field.dataType() == DataType.UNKNOWN) {
                    problems.add(ReportProblem.ofTemplate(base + ".optionSource.fieldId",
                            ReportInvalidReason.FIELD_TYPE_UNSUPPORTED,
                            "参数“" + param.name() + "”的候选值字段是未知类型，报表不支持未知类型字段"));
                    typeValid = false;
                } else {
                    ParameterValueType fieldType = toParameterValueType(field.dataType());
                    if (fieldType == null) {
                        problems.add(ReportProblem.ofTemplate(base + ".optionSource.fieldId",
                                ReportInvalidReason.PARAMETER_TYPE_MISMATCH,
                                "参数“" + param.name() + "”的候选值字段类型 " + field.dataType() + " 不能用于选择型参数"));
                        typeValid = false;
                    } else if (param.type() == ParameterType.MULTI_SELECT && fieldType == ParameterValueType.BOOLEAN) {
                        problems.add(ReportProblem.ofTemplate(base + ".optionSource.fieldId",
                                ReportInvalidReason.PARAMETER_TYPE_MISMATCH,
                                "参数“" + param.name() + "”是多选参数，不能绑定布尔类型的候选值字段"));
                        typeValid = false;
                    } else if (param.valueType() != null && param.valueType() != fieldType) {
                        problems.add(ReportProblem.ofTemplate(base + ".optionSource.fieldId",
                                ReportInvalidReason.PARAMETER_TYPE_MISMATCH,
                                "参数“" + param.name() + "”的值类型与候选值字段类型不一致"));
                        typeValid = false;
                    } else {
                        effectiveType = fieldType;
                    }
                }
            } else if (typeValid) {
                effectiveType = param.valueType() != null ? param.valueType() : ParameterValueType.STRING;
            }
        }

        if (param.defaultValue() != null) {
            checkParameterDefaultStep4(base, param, effectiveType, typeValid, problems);
        }
        return effectiveType;
    }

    private static void checkParameterDefaultStep4(String base, Parameter param, ParameterValueType effectiveType,
            boolean typeValid, List<ReportProblem> problems) {
        if (param.defaultValue() instanceof RelativeDefault rel) {
            if (param.type() == ParameterType.SINGLE_SELECT || param.type() == ParameterType.MULTI_SELECT) {
                problems.add(ReportProblem.ofTemplate(base + ".defaultValue.mode",
                        ReportInvalidReason.PARAMETER_TYPE_MISMATCH,
                        "参数“" + param.name() + "”不支持相对时间默认值，请改用固定默认值"));
            } else if (param.type() == ParameterType.MONTH
                    && rel.preset() != RelativePreset.THIS_MONTH && rel.preset() != RelativePreset.LAST_MONTH) {
                problems.add(ReportProblem.ofTemplate(base + ".defaultValue.preset",
                        ReportInvalidReason.PARAMETER_TYPE_MISMATCH,
                        "月份参数“" + param.name() + "”的相对默认值只能是本月或上月"));
            }
            return;
        }
        if (!(param.defaultValue() instanceof FixedDefault fixed)) {
            return;
        }
        if (!typeValid) {
            return;
        }
        Object value = fixed.value();
        switch (param.type()) {
            case SINGLE_SELECT -> {
                if (value instanceof List<?> || !matchesScalarType(value, effectiveType)) {
                    problems.add(ReportProblem.ofTemplate(base + ".defaultValue.value",
                            ReportInvalidReason.PARAMETER_TYPE_MISMATCH,
                            "参数“" + param.name() + "”的默认值与参数类型不匹配"));
                }
            }
            case MULTI_SELECT -> {
                if (!(value instanceof List<?> list) || list.isEmpty() || list.size() > MAX_MULTI_VALUES
                        || list.stream().anyMatch(v -> v == null || !matchesScalarType(v, effectiveType))) {
                    problems.add(ReportProblem.ofTemplate(base + ".defaultValue.value",
                            ReportInvalidReason.PARAMETER_TYPE_MISMATCH,
                            "参数“" + param.name() + "”的默认值必须是 1～" + MAX_MULTI_VALUES + " 个匹配类型的取值"));
                }
            }
            case DATE_RANGE -> {
                if (!isValidDateRange(value)) {
                    problems.add(ReportProblem.ofTemplate(base + ".defaultValue.value",
                            ReportInvalidReason.PARAMETER_TYPE_MISMATCH,
                            "日期范围参数“" + param.name() + "”的默认值须为 [开始, 结束]（YYYY-MM-DD 或 null，不能全空且开始不能晚于结束）"));
                }
            }
            case MONTH -> {
                if (!(value instanceof String s) || parseStrictMonth(s) == null) {
                    problems.add(ReportProblem.ofTemplate(base + ".defaultValue.value",
                            ReportInvalidReason.PARAMETER_TYPE_MISMATCH,
                            "月份参数“" + param.name() + "”的默认值必须是合法的 YYYY-MM 格式"));
                }
            }
        }
    }

    private static boolean matchesScalarType(Object value, ParameterValueType valueType) {
        if (value == null || valueType == null) {
            return false;
        }
        return switch (valueType) {
            case STRING -> value instanceof String s && s.indexOf('\u0000') < 0
                    && s.codePointCount(0, s.length()) <= MAX_STRING_LENGTH;
            case INTEGER -> isWholeNumber(value);
            case DECIMAL -> value instanceof Long || value instanceof Integer || value instanceof BigDecimal;
            case BOOLEAN -> value instanceof Boolean;
        };
    }

    private static boolean isWholeNumber(Object value) {
        if (value instanceof Long || value instanceof Integer) {
            return true;
        }
        if (value instanceof BigDecimal d) {
            try {
                d.longValueExact();
                return true;
            } catch (ArithmeticException e) {
                return false;
            }
        }
        return false;
    }

    private static boolean isValidDateRange(Object value) {
        if (!(value instanceof List<?> list) || list.size() != 2) {
            return false;
        }
        Object rawStart = list.get(0);
        Object rawEnd = list.get(1);
        if (rawStart == null && rawEnd == null) {
            return false;
        }
        LocalDate start = null;
        if (rawStart != null) {
            if (!(rawStart instanceof String s) || (start = parseStrictDate(s)) == null) {
                return false;
            }
        }
        LocalDate end = null;
        if (rawEnd != null) {
            if (!(rawEnd instanceof String s) || (end = parseStrictDate(s)) == null) {
                return false;
            }
        }
        return start == null || end == null || !start.isAfter(end);
    }

    private static void checkSourceFiltersStep4(int sourceIndex, Source source, DatasetLookup.Dataset dataset,
            Map<Long, DatasetLookup.Field> fieldMap, Map<String, Parameter> paramsById,
            Map<String, ParameterValueType> effectiveValueTypes, List<ReportProblem> problems) {
        List<Filter> filters = source.filters();
        if (filters.isEmpty()) {
            return;
        }
        if (filters.size() > MAX_FILTERS) {
            problems.add(ReportProblem.ofSource("sources[" + sourceIndex + "].filters", source.id(),
                    ReportInvalidReason.VALUE_COUNT, "来源“" + source.name() + "”：筛选条件最多 " + MAX_FILTERS + " 个"));
        }
        for (int j = 0; j < filters.size(); j++) {
            Filter filter = filters.get(j);
            String path = "sources[" + sourceIndex + "].filters[" + j + "]";
            if (filter.parameterId() == null) {
                if (filter.dateOffset() != null) {
                    problems.add(ReportProblem.ofSource(path + ".dateOffset", source.id(),
                            ReportInvalidReason.OFFSET_NOT_ALLOWED,
                            "来源“" + source.name() + "”：只有引用日期类参数的筛选条件才能设置时间偏移"));
                    continue;
                }
                ReportQuery.Filter qf = toQueryFilter(path, filter);
                for (FilterProblem fp : QueryService.checkFilters(dataset.fields(), List.of(qf))) {
                    problems.add(ReportProblem.ofSource(fp.path(), source.id(), mapFilterReason(fp.reason()),
                            "来源“" + source.name() + "”：" + fp.message()));
                }
            } else {
                ReportProblem problem = checkParameterizedFilterStep4(path, source, filter, fieldMap, paramsById,
                        effectiveValueTypes);
                if (problem != null) {
                    problems.add(problem);
                }
            }
        }
    }

    private static ReportProblem checkParameterizedFilterStep4(String path, Source source, Filter filter,
            Map<Long, DatasetLookup.Field> fieldMap, Map<String, Parameter> paramsById,
            Map<String, ParameterValueType> effectiveValueTypes) {
        DatasetLookup.Field field = fieldMap.get(filter.fieldId());
        if (field == null) {
            return ReportProblem.ofSource(path + ".fieldId", source.id(), ReportInvalidReason.FIELD_NOT_FOUND,
                    "来源“" + source.name() + "”：筛选条件的字段不属于该数据集");
        }
        if (field.dataType() == DataType.UNKNOWN) {
            return ReportProblem.ofSource(path + ".fieldId", source.id(), ReportInvalidReason.FIELD_TYPE_UNSUPPORTED,
                    "来源“" + source.name() + "”：不支持用未知类型的字段筛选");
        }
        FilterOperator op = filter.operator();
        if (op == FilterOperator.IS_NULL || op == FilterOperator.IS_NOT_NULL) {
            return ReportProblem.ofSource(path + ".operator", source.id(), ReportInvalidReason.OPERATOR_NOT_ALLOWED,
                    "来源“" + source.name() + "”：IS_NULL 和 IS_NOT_NULL 运算符不能引用参数");
        }
        Parameter param = paramsById.get(filter.parameterId());
        if (param == null) {
            return ReportProblem.ofSource(path + ".parameterId", source.id(), ReportInvalidReason.PARAMETER_NOT_FOUND,
                    "来源“" + source.name() + "”：引用的参数不存在");
        }
        switch (param.type()) {
            case SINGLE_SELECT -> {
                ParameterValueType vt = effectiveValueTypes.get(param.id());
                if (vt != null && toParameterValueType(field.dataType()) != vt) {
                    return ReportProblem.ofSource(path + ".parameterId", source.id(),
                            ReportInvalidReason.PARAMETER_TYPE_MISMATCH,
                            "来源“" + source.name() + "”：参数“" + param.name() + "”的类型与字段类型不匹配");
                }
                if (!op.accepts(field.dataType()) || !isSingleSelectOperator(op)) {
                    return ReportProblem.ofSource(path + ".operator", source.id(),
                            ReportInvalidReason.OPERATOR_NOT_ALLOWED,
                            "来源“" + source.name() + "”：单选参数不支持 " + op + " 运算符");
                }
                if (filter.dateOffset() != null) {
                    return ReportProblem.ofSource(path + ".dateOffset", source.id(),
                            ReportInvalidReason.OFFSET_NOT_ALLOWED,
                            "来源“" + source.name() + "”：单选参数不能设置时间偏移");
                }
            }
            case MULTI_SELECT -> {
                ParameterValueType vt = effectiveValueTypes.get(param.id());
                if (vt != null && toParameterValueType(field.dataType()) != vt) {
                    return ReportProblem.ofSource(path + ".parameterId", source.id(),
                            ReportInvalidReason.PARAMETER_TYPE_MISMATCH,
                            "来源“" + source.name() + "”：参数“" + param.name() + "”的类型与字段类型不匹配");
                }
                if (!op.accepts(field.dataType()) || !op.isListOperator()) {
                    return ReportProblem.ofSource(path + ".operator", source.id(),
                            ReportInvalidReason.OPERATOR_NOT_ALLOWED,
                            "来源“" + source.name() + "”：多选参数不支持 " + op + " 运算符");
                }
                if (filter.dateOffset() != null) {
                    return ReportProblem.ofSource(path + ".dateOffset", source.id(),
                            ReportInvalidReason.OFFSET_NOT_ALLOWED,
                            "来源“" + source.name() + "”：多选参数不能设置时间偏移");
                }
            }
            case DATE_RANGE -> {
                if (!field.dataType().isTemporal()) {
                    return ReportProblem.ofSource(path + ".parameterId", source.id(),
                            ReportInvalidReason.PARAMETER_TYPE_MISMATCH,
                            "来源“" + source.name() + "”：日期范围参数只能绑定到日期或日期时间字段");
                }
                if (op != FilterOperator.BETWEEN) {
                    return ReportProblem.ofSource(path + ".operator", source.id(),
                            ReportInvalidReason.OPERATOR_NOT_ALLOWED,
                            "来源“" + source.name() + "”：日期范围参数只允许使用 BETWEEN 运算符");
                }
            }
            case MONTH -> {
                if (!field.dataType().isTemporal()) {
                    return ReportProblem.ofSource(path + ".parameterId", source.id(),
                            ReportInvalidReason.PARAMETER_TYPE_MISMATCH,
                            "来源“" + source.name() + "”：月份参数只能绑定到日期或日期时间字段");
                }
                if (!isMonthOperator(op)) {
                    return ReportProblem.ofSource(path + ".operator", source.id(),
                            ReportInvalidReason.OPERATOR_NOT_ALLOWED,
                            "来源“" + source.name() + "”：月份参数只允许使用 BETWEEN、GTE、LTE、GT、LT 运算符");
                }
                if (filter.dateOffset() != null && filter.dateOffset().unit() == DateOffsetUnit.DAY) {
                    return ReportProblem.ofSource(path + ".dateOffset", source.id(),
                            ReportInvalidReason.OFFSET_NOT_ALLOWED,
                            "来源“" + source.name() + "”：月份参数的时间偏移单位只能是 MONTH 或 YEAR");
                }
            }
        }
        return null;
    }

    private static boolean isSingleSelectOperator(FilterOperator op) {
        return switch (op) {
            case EQ, NE, GT, GTE, LT, LTE, CONTAINS -> true;
            case BETWEEN, IN, NOT_IN, IS_NULL, IS_NOT_NULL -> false;
        };
    }

    private static boolean isMonthOperator(FilterOperator op) {
        return switch (op) {
            case BETWEEN, GTE, LTE, GT, LT -> true;
            case EQ, NE, IN, NOT_IN, CONTAINS, IS_NULL, IS_NOT_NULL -> false;
        };
    }

    private static ReportProblem checkBoundCellStep4(Cell cell, Bound bound, Map<Long, DatasetLookup.Field> fields,
            String basePath) {
        String name = TemplateParser.cellName(cell.row(), cell.column());
        DatasetLookup.Field field = fields.get(bound.fieldId());
        if (field == null) {
            return cellProblem(basePath + ".content.fieldId", cell, null, ReportInvalidReason.FIELD_NOT_FOUND,
                    name + " 使用的字段不属于该数据集，请重新选择");
        }
        if (field.dataType() == DataType.UNKNOWN) {
            return cellProblem(basePath + ".content.fieldId", cell, null, ReportInvalidReason.FIELD_TYPE_UNSUPPORTED,
                    name + " 使用了未知类型的字段，报表不支持未知类型字段");
        }
        return switch (bound) {
            case Group group -> checkGroupStep4(cell, name, field, group, basePath);
            case Aggregate aggregate -> checkAggregateStep4(cell, name, field, aggregate, basePath);
            case Detail detail -> checkDetailSortsStep4(cell, name, fields, detail, basePath);
            case ReportTemplate.Value ignored -> null;
        };
    }

    private static ReportProblem checkGroupStep4(Cell cell, String name, DatasetLookup.Field field, Group group,
            String basePath) {
        boolean temporal = field.dataType().isTemporal();
        if (temporal && group.timeGrain() == null) {
            return cellProblem(basePath + ".content.timeGrain", cell, null, ReportInvalidReason.GRAIN_REQUIRED,
                    name + " 按日期字段分组时必须选择时间粒度，请先选择粒度");
        }
        if (!temporal && group.timeGrain() != null) {
            return cellProblem(basePath + ".content.timeGrain", cell, null, ReportInvalidReason.TIME_GRAIN_NOT_ALLOWED,
                    name + " 不是日期字段，不能设置时间粒度，请清除粒度");
        }
        return null;
    }

    private static ReportProblem checkAggregateStep4(Cell cell, String name, DatasetLookup.Field field,
            Aggregate aggregate, String basePath) {
        if (!aggregate.aggregation().accepts(field.dataType())) {
            return cellProblem(basePath + ".content.aggregation", cell, null,
                    ReportInvalidReason.AGGREGATION_NOT_ALLOWED,
                    name + " 的汇总方式 " + aggregate.aggregation() + " 不适用于 " + field.dataType()
                            + " 类型的字段，请改选其他汇总方式");
        }
        return null;
    }

    private static ReportProblem checkDetailSortsStep4(Cell cell, String name, Map<Long, DatasetLookup.Field> fields,
            Detail detail, String basePath) {
        List<Sort> sorts = detail.sorts();
        for (int i = 0; i < sorts.size(); i++) {
            DatasetLookup.Field sortField = fields.get(sorts.get(i).fieldId());
            if (sortField == null) {
                return cellProblem(basePath + ".content.sorts[" + i + "].fieldId", cell, null,
                        ReportInvalidReason.FIELD_NOT_FOUND, name + " 的排序字段不属于该数据集，请重新选择");
            }
            if (sortField.dataType() == DataType.UNKNOWN) {
                return cellProblem(basePath + ".content.sorts[" + i + "].fieldId", cell, null,
                        ReportInvalidReason.FIELD_TYPE_UNSUPPORTED, name + " 的排序字段是未知类型，报表不支持未知类型字段");
            }
        }
        return null;
    }

    private static ReportQuery.Filter toQueryFilter(String path, Filter f) {
        List<JsonNode> values = new ArrayList<>(f.values().size());
        for (Object v : f.values()) {
            values.add(toJsonNode(v));
        }
        return new ReportQuery.Filter(f.fieldId(), f.operator(), values, path);
    }

    private static JsonNode toJsonNode(Object value) {
        return switch (value) {
            case String s -> StringNode.valueOf(s);
            case Boolean b -> BooleanNode.valueOf(b);
            case Long l -> LongNode.valueOf(l);
            case Integer i -> LongNode.valueOf(i);
            case BigDecimal d -> DecimalNode.valueOf(d);
            case Number n -> DecimalNode.valueOf(new BigDecimal(n.toString()));
            case null, default -> NullNode.getInstance();
        };
    }

    private static ReportInvalidReason mapFilterReason(ChartSpecErrorReason reason) {
        return switch (reason) {
            case FIELD_NOT_FOUND -> ReportInvalidReason.FIELD_NOT_FOUND;
            case FIELD_TYPE_UNSUPPORTED -> ReportInvalidReason.FIELD_TYPE_UNSUPPORTED;
            case OPERATOR_NOT_ALLOWED -> ReportInvalidReason.OPERATOR_NOT_ALLOWED;
            case VALUE_COUNT -> ReportInvalidReason.VALUE_COUNT;
            case VALUE_TYPE_MISMATCH -> ReportInvalidReason.VALUE_TYPE_MISMATCH;
            default -> throw new IllegalStateException("Unexpected filter problem reason: " + reason);
        };
    }

    private static DatasetLookup.Dataset requireDataset(Map<Long, DatasetLookup.Dataset> datasets, Source source) {
        DatasetLookup.Dataset dataset = datasets.get(source.datasetId());
        if (dataset == null) {
            throw new IllegalArgumentException("Missing dataset " + source.datasetId() + " for source " + source.id());
        }
        return dataset;
    }

    // ---- step 5 ------------------------------------------------------------------------------------

    private static void checkStep5(List<Cell> ordered, Map<String, Cell> directParents,
            Map<String, Integer> originalIndices) {
        List<ReportProblem> problems = new ArrayList<>();
        for (Cell cell : ordered) {
            ReportProblem problem = checkCellStep5(cell, directParents, cellPath(cell, originalIndices));
            if (problem != null) {
                problems.add(problem);
            }
        }
        if (!problems.isEmpty()) {
            throw ReportInvalidDetails.exception(problems);
        }
    }

    private static ReportProblem checkCellStep5(Cell cell, Map<String, Cell> directParents, String basePath) {
        String name = TemplateParser.cellName(cell.row(), cell.column());
        Content content = cell.content();

        // 1. EXPAND_INVALID
        boolean mustExpand = Parents.canExpand(content);
        if (mustExpand && cell.expand() != Expand.DOWN) {
            return cellProblem(basePath + ".expand", cell, null, ReportInvalidReason.EXPAND_INVALID,
                    name + " 必须向下扩展，请把扩展方向设为向下");
        }
        if (!mustExpand && cell.expand() != null) {
            return cellProblem(basePath + ".expand", cell, null, ReportInvalidReason.EXPAND_INVALID,
                    name + " 不能扩展，请取消扩展方向");
        }

        // 2. SORT_REQUIRED
        if (content instanceof Detail detail && detail.sorts().isEmpty()) {
            return cellProblem(basePath + ".content.sorts", cell, null, ReportInvalidReason.SORT_REQUIRED,
                    name + " 是明细格，至少需要 1 个排序键，请添加排序键");
        }

        // 3. PARENT_DIRECTION
        Cell parent = directParents.get(cell.id());
        if (parent != null && !Parents.isValidDownExpander(parent)) {
            String parentName = TemplateParser.cellName(parent.row(), parent.column());
            return cellProblem(basePath + ".leftParent", cell, parent.id(), ReportInvalidReason.PARENT_DIRECTION,
                    name + " 的左父格 " + parentName + " 不是向下扩展的格子，请改选向下扩展的格子或设为无");
        }

        // 4. PARENT_CYCLE
        if (parent != null && inCycle(cell, directParents)) {
            return cellProblem(basePath + ".leftParent", cell, null, ReportInvalidReason.PARENT_CYCLE,
                    name + " 的左父格形成了循环引用，请修改左父格");
        }

        // 5. UNDER_DETAIL (GROUP, DETAIL or AGGREGATE with a DETAIL ancestor, excluding self)
        if (content instanceof Group || content instanceof Detail || content instanceof Aggregate) {
            Cell detailAncestor = firstDetailAncestor(cell, directParents);
            if (detailAncestor != null) {
                String detailName = TemplateParser.cellName(detailAncestor.row(), detailAncestor.column());
                String kind = content instanceof Group ? "分组" : content instanceof Detail ? "明细" : "汇总";
                return cellProblem(basePath + ".leftParent", cell, detailAncestor.id(),
                        ReportInvalidReason.UNDER_DETAIL,
                        name + " 在明细格 " + detailName + " 下面，不能放" + kind + "，请修改左父格或改用取值");
            }
        }
        return null;
    }

    private static boolean inCycle(Cell start, Map<String, Cell> directParents) {
        Set<String> visited = new HashSet<>();
        Cell cursor = directParents.get(start.id());
        while (cursor != null && Parents.isValidDownExpander(cursor)) {
            if (cursor.id().equals(start.id())) {
                return true;
            }
            if (!visited.add(cursor.id())) {
                return false;
            }
            cursor = directParents.get(cursor.id());
        }
        return false;
    }

    private static Cell firstDetailAncestor(Cell start, Map<String, Cell> directParents) {
        Set<String> visited = new HashSet<>();
        visited.add(start.id());
        Cell cursor = directParents.get(start.id());
        while (cursor != null && Parents.isValidDownExpander(cursor) && visited.add(cursor.id())) {
            if (cursor.content() instanceof Detail) {
                return cursor;
            }
            cursor = directParents.get(cursor.id());
        }
        return null;
    }

    // ---- step 6 ------------------------------------------------------------------------------------

    private static void checkStep6(List<Cell> ordered, Parents parents, Map<String, Integer> originalIndices) {
        List<ReportProblem> problems = new ArrayList<>();
        List<Block> blocks = parents.blocks();
        for (Cell cell : ordered) {
            if (!(cell.content() instanceof Bound) || !parents.anchors(cell.id()).isEmpty()) {
                continue;
            }
            // blocks is ordered by expander's (row, column), so the first match is the earliest.
            for (Block block : blocks) {
                if (block.contains(cell.row())) {
                    String name = TemplateParser.cellName(cell.row(), cell.column());
                    String blockName = TemplateParser.cellName(block.expander().row(), block.expander().column());
                    problems.add(cellProblem(cellPath(cell, originalIndices) + ".leftParent", cell,
                            block.expander().id(), ReportInvalidReason.PARENT_REQUIRED,
                            name + " 位于 " + blockName + " 展开的行里，必须设置左父格，请把左父格设到该块内或移到块外"));
                    break;
                }
            }
        }
        if (!problems.isEmpty()) {
            throw ReportInvalidDetails.exception(problems);
        }
    }

    // ---- step 7 ------------------------------------------------------------------------------------

    private static void checkStep7(ReportTemplate template, List<Cell> ordered, Parents parents,
            Map<String, Integer> originalIndices) {
        Map<String, ReportProblem> problemsByCell = new HashMap<>();

        // 1. BLOCKS_OVERLAP: two expanders with the same direct left parent whose blocks overlap but are not identical.
        List<Block> blocks = parents.blocks();
        for (int j = 1; j < blocks.size(); j++) {
            Block later = blocks.get(j);
            Cell laterParent = parents.leftParent(later.expander().id());
            for (int i = 0; i < j; i++) {
                Block earlier = blocks.get(i);
                if (!sameCell(laterParent, parents.leftParent(earlier.expander().id()))) {
                    continue;
                }
                if (blocksOverlap(earlier, later)) {
                    String laterName = TemplateParser.cellName(later.expander().row(), later.expander().column());
                    String earlierName = TemplateParser.cellName(earlier.expander().row(), earlier.expander().column());
                    problemsByCell.put(later.expander().id(), cellProblem(cellPath(later.expander(), originalIndices),
                            later.expander(), earlier.expander().id(), ReportInvalidReason.BLOCKS_OVERLAP,
                            laterName + " 和 " + earlierName + " 两个块占的模板行不一致且有重叠，请补齐空文字格使行数相同，或分开放在不同行"));
                    break;
                }
            }
        }

        // 2. CELLS_OVERLAP: two cells in the same column that may expand to the same result row.
        Map<Integer, List<Cell>> byColumn = new LinkedHashMap<>();
        for (Cell cell : ordered) {
            byColumn.computeIfAbsent(cell.column(), ignored -> new ArrayList<>()).add(cell);
        }
        for (List<Cell> columnCells : byColumn.values()) {
            for (int j = 1; j < columnCells.size(); j++) {
                Cell later = columnCells.get(j);
                if (problemsByCell.containsKey(later.id())) {
                    continue;
                }
                for (int i = 0; i < j; i++) {
                    Cell earlier = columnCells.get(i);
                    if (cellsOverlap(earlier, later, parents)) {
                        String laterName = TemplateParser.cellName(later.row(), later.column());
                        String earlierName = TemplateParser.cellName(earlier.row(), earlier.column());
                        problemsByCell.put(later.id(), cellProblem(cellPath(later, originalIndices), later,
                                earlier.id(), ReportInvalidReason.CELLS_OVERLAP,
                                laterName + " 会和 " + earlierName + " 展开的行重叠，请调整左父格或移到其他位置"));
                        break;
                    }
                }
            }
        }

        if (!problemsByCell.isEmpty()) {
            List<ReportProblem> sorted = new ArrayList<>(problemsByCell.size());
            for (Cell cell : ordered) {
                ReportProblem problem = problemsByCell.get(cell.id());
                if (problem != null) {
                    sorted.add(problem);
                }
            }
            throw ReportInvalidDetails.exception(sorted);
        }

        // 3. Query count limit (架构 §2.15.4).
        if (queryCount(template, parents) > MAX_QUERIES) {
            throw ReportTooLargeDetails.exception(Limit.QUERIES, MAX_QUERIES,
                    "报表需要执行的查询超过 " + MAX_QUERIES + " 条，请减少分组层级或独立的汇总块");
        }
    }

    private static boolean blocksOverlap(Block a, Block b) {
        boolean same = a.startRow() == b.startRow() && a.endRow() == b.endRow();
        boolean disjoint = a.endRow() < b.startRow() || b.endRow() < a.startRow();
        return !same && !disjoint;
    }

    private static boolean cellsOverlap(Cell first, Cell second, Parents parents) {
        List<Cell> a1 = parents.anchors(first.id());
        List<Cell> a2 = parents.anchors(second.id());
        int common = 0;
        while (common < a1.size() && common < a2.size() && a1.get(common).id().equals(a2.get(common).id())) {
            common++;
        }
        Cell e1 = common < a1.size() ? a1.get(common) : null;
        Cell e2 = common < a2.size() ? a2.get(common) : null;
        if (e1 == null && e2 == null) {
            return first.row() == second.row();
        }
        if (e1 != null && e2 != null) {
            Block b1 = parents.block(e1.id());
            Block b2 = parents.block(e2.id());
            return b1.startRow() == b2.startRow() && b1.endRow() == b2.endRow();
        }
        if (e1 != null) {
            return parents.block(e1.id()).contains(second.row());
        }
        return parents.block(e2.id()).contains(first.row());
    }

    /**
     * Number of SQL queries this template will execute across all sources (架构 §2.15.4).
     */
    static int queryCount(ReportTemplate template, Parents parents) {
        Map<String, List<Cell>> boundBySource = new LinkedHashMap<>();
        for (Cell cell : template.cells()) {
            if (cell.content() instanceof Bound bound) {
                boundBySource.computeIfAbsent(bound.sourceId(), ignored -> new ArrayList<>()).add(cell);
            }
        }
        int total = 0;
        for (List<Cell> cells : boundBySource.values()) {
            total += sourceQueryCount(cells, parents);
        }
        return total;
    }

    private static int sourceQueryCount(List<Cell> cells, Parents parents) {
        int details = 0;
        int uniqueValues = 0;
        Set<List<String>> aggregateKeys = new LinkedHashSet<>();
        List<List<String>> coveredByAggOrDetail = new ArrayList<>();
        List<List<String>> groupKeyLists = new ArrayList<>();

        for (Cell cell : cells) {
            List<Cell> anchors = parents.anchors(cell.id());
            List<String> groupKeys = groupKeys(anchors);
            switch (cell.content()) {
                case Detail ignored -> {
                    details++;
                    coveredByAggOrDetail.add(groupKeys);
                }
                case Aggregate ignored -> {
                    if (aggregateKeys.add(groupKeys)) {
                        coveredByAggOrDetail.add(groupKeys);
                    }
                }
                case ReportTemplate.Value ignored -> {
                    boolean underDetail = anchors.stream().anyMatch(a -> a.content() instanceof Detail);
                    if (!underDetail) {
                        uniqueValues++;
                    }
                }
                case Group ignored -> groupKeyLists.add(groupKeys);
                case ReportTemplate.Text ignored -> {
                    // unreachable for bound cells
                }
            }
        }

        // Deepest GROUP combinations first so an outer group reuses an inner group's measure-less query.
        groupKeyLists.sort(Comparator.comparingInt((List<String> keys) -> keys.size()).reversed());
        int extraGroupQueries = 0;
        for (List<String> keys : groupKeyLists) {
            boolean covered = coveredByAggOrDetail.stream().anyMatch(existing -> existing.containsAll(keys));
            if (!covered) {
                extraGroupQueries++;
                coveredByAggOrDetail.add(keys);
            }
        }
        return details + aggregateKeys.size() + uniqueValues + extraGroupQueries;
    }

    private static List<String> groupKeys(List<Cell> anchors) {
        List<String> keys = new ArrayList<>();
        for (Cell anchor : anchors) {
            if (anchor.content() instanceof Group) {
                keys.add(anchor.id());
            }
        }
        return List.copyOf(keys);
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private static boolean sameCell(Cell a, Cell b) {
        if (a == null || b == null) {
            return a == b;
        }
        return a.id().equals(b.id());
    }

    private static String cellPath(Cell cell, Map<String, Integer> originalIndices) {
        Integer index = originalIndices.get(cell.id());
        if (index == null) {
            throw new IllegalArgumentException("Missing original index for cell " + cell.id());
        }
        return "cells[" + index + "]";
    }

    private static ReportProblem cellProblem(String path, Cell cell, String relatedCellId, ReportInvalidReason reason,
            String message) {
        return new ReportProblem(path, cell.id(), relatedCellId, null, reason, message);
    }
}
