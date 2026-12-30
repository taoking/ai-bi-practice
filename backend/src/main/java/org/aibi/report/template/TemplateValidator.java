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
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import org.aibi.common.type.DataType;
import org.aibi.query.QueryService;
import org.aibi.query.request.FilterProblem;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.spec.ChartSpecErrorReason;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.SpecValidator;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.formula.FormulaChecks;
import org.aibi.report.formula.FormulaChecks.CheckedFormula;
import org.aibi.report.template.Parents.Block;
import org.aibi.report.template.ReportTemplate.Aggregate;
import org.aibi.report.template.ReportTemplate.Bound;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Condition;
import org.aibi.report.template.ReportTemplate.ConditionOperator;
import org.aibi.report.template.ReportTemplate.Content;
import org.aibi.report.template.ReportTemplate.DateOffsetUnit;
import org.aibi.report.template.ReportTemplate.Detail;
import org.aibi.report.template.ReportTemplate.Expand;
import org.aibi.report.template.ReportTemplate.Filter;
import org.aibi.report.template.ReportTemplate.FixedDefault;
import org.aibi.report.template.ReportTemplate.Formula;
import org.aibi.report.template.ReportTemplate.Group;
import org.aibi.report.template.ReportTemplate.OptionSource;
import org.aibi.report.template.ReportTemplate.Parameter;
import org.aibi.report.template.ReportTemplate.ParameterType;
import org.aibi.report.template.ReportTemplate.ParameterValueType;
import org.aibi.report.template.ReportTemplate.RelativeDefault;
import org.aibi.report.template.ReportTemplate.RelativePreset;
import org.aibi.report.template.ReportTemplate.Sort;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTemplate.SourceLink;
import org.aibi.report.template.ReportTemplate.Text;
import org.aibi.report.template.ReportTooLargeDetails.Limit;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.BooleanNode;
import tools.jackson.databind.node.DecimalNode;
import tools.jackson.databind.node.LongNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.StringNode;

/**
 * Steps 4 to 10 of the template checks (openapi {@code ReportTemplate}, CR-008 §3.4, 架构 §2.15.1), run after the
 * datasets are known to exist and be usable. A step stops as soon as it finds any problem: at most one per cell,
 * parameter and source/filter problems first, cell problems ordered by row and column.
 */
public final class TemplateValidator {

    /** Maximum number of SQL queries one report may execute (openapi {@code ReportTooLargeDetails.QUERIES}). */
    public static final int MAX_QUERIES = 30;
    private static final int MAX_FILTERS = 20;
    private static final int MAX_MULTI_VALUES = 1000;
    /** As many as values of the result have. */
    private static final int MAX_CONDITION_DECIMALS = 8;
    private static final int MAX_CONDITION_DIGITS = 15;
    private static final Pattern DATE_PATTERN = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final Pattern MONTH_PATTERN = Pattern.compile("\\d{4}-\\d{2}");
    private static final DateTimeFormatter STRICT_DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter STRICT_MONTH = DateTimeFormatter.ofPattern("uuuu-MM")
            .withResolverStyle(ResolverStyle.STRICT);

    private TemplateValidator() {
    }

    /**
     * Validates a template whose cells and links are already in their path order (e.g. a stored normal form or a direct
     * test).
     *
     * @return resolved parents, anchors and blocks
     * @throws org.aibi.common.error.ApiException 422 {@code REPORT_INVALID} or {@code REPORT_TOO_LARGE}
     */
    public static Parents validate(ReportTemplate template, Map<Long, DatasetLookup.Dataset> datasets) {
        return validate(template, datasets, SentPositions.of(template)).parents();
    }

    /**
     * What the checks found out about a template, for showing the report.
     *
     * @param parents  resolved parents, anchors and blocks
     * @param formulas each after all those it refers to
     */
    public record Checked(Parents parents, List<CheckedFormula> formulas) {
    }

    /**
     * Validates a normalized template while reporting the {@code path}s of the template as sent.
     *
     * @param sent of the template before normalization
     * @throws org.aibi.common.error.ApiException 422 {@code REPORT_INVALID} or {@code REPORT_TOO_LARGE}
     */
    public static Checked validate(ReportTemplate template, Map<Long, DatasetLookup.Dataset> datasets,
            SentPositions sent) {
        Objects.requireNonNull(template, "template");
        Objects.requireNonNull(datasets, "datasets");
        Map<String, Integer> originalCellIndices = sent.cells();

        List<Cell> ordered = Parents.orderedCells(template);
        Map<String, Cell> cellsById = Parents.indexById(ordered);

        // Step 4: parameters, fields, aggregations, time grains, filters, links.
        checkStep4(template, ordered, cellsById, datasets, sent);

        // Step 5: expand direction, detail sort keys, parents of the other direction, parent direction, cycles, under DETAIL.
        Map<Axis, Map<String, Cell>> directParents = Parents.resolveDirect(ordered, cellsById);
        checkStep5(ordered, directParents, originalCellIndices);

        Parents parents = Parents.build(ordered, directParents);

        // Step 6: expanding cells in blocks of the other direction, merged cells crossing a block, bound cells inside a
        // block without an anchor of that direction, missing links.
        checkStep6(template, ordered, parents, originalCellIndices);

        // Step 7: overlapping blocks, overlapping cells, header rows and query count limit.
        checkStep7(template, ordered, parents, datasets, originalCellIndices);

        // Steps 8 and 9: formulas.
        List<CheckedFormula> formulas = FormulaChecks.check(template, parents, datasets, originalCellIndices);

        // Step 10: conditions, which need the types of the formulas.
        checkStep10(ordered, CellTypes.of(template, formulas, datasets), originalCellIndices);
        return new Checked(parents, formulas);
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
                resolved, template.columnWidths(), template.sources(), template.cells(), template.page()) : template;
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

    private static void checkStep4(ReportTemplate template, List<Cell> ordered, Map<String, Cell> cellsById,
            Map<Long, DatasetLookup.Dataset> datasets, SentPositions sent) {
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

        // 2. Source-level checks: filters, then links, source by source.
        Map<String, Map<Long, DatasetLookup.Field>> fieldsBySource = new HashMap<>(template.sources().size() * 2);
        for (Source source : template.sources()) {
            DatasetLookup.Dataset dataset = requireDataset(datasets, source);
            Map<Long, DatasetLookup.Field> fieldMap = new HashMap<>(dataset.fields().size() * 2);
            for (DatasetLookup.Field field : dataset.fields()) {
                fieldMap.put(field.id(), field);
            }
            fieldsBySource.put(source.id(), fieldMap);
        }
        for (int i = 0; i < template.sources().size(); i++) {
            Source source = template.sources().get(i);
            checkSourceFiltersStep4(i, source, requireDataset(datasets, source), fieldsBySource.get(source.id()),
                    paramsById, effectiveValueTypes, problems);
            checkSourceLinksStep4("sources[" + i + "]", source, cellsById, fieldsBySource, sent, problems);
        }

        // 3. Cell-level checks, ordered by row and column; at most one problem per cell.
        for (Cell cell : ordered) {
            if (!(cell.content() instanceof Bound bound)) {
                continue;
            }
            Map<Long, DatasetLookup.Field> fields = fieldsBySource.get(bound.sourceId());
            ReportProblem problem = checkBoundCellStep4(cell, bound, fields, cellPath(cell, sent.cells()));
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
                    && s.length() <= SpecValidator.MAX_STRING_VALUE_LENGTH;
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

    /** In the order of their paths. What a link needs of the cell it is to, the parser has checked. */
    private static void checkSourceLinksStep4(String sourcePath, Source source, Map<String, Cell> cellsById,
            Map<String, Map<Long, DatasetLookup.Field>> fieldsBySource, SentPositions sent,
            List<ReportProblem> problems) {
        List<SourceLink> links = source.links().stream()
                .sorted(Comparator.comparingInt((SourceLink link) -> sent.link(source, link))).toList();
        for (SourceLink link : links) {
            Cell cell = cellsById.get(link.cellId());
            Group group = (Group) cell.content();
            DatasetLookup.Field field = fieldsBySource.get(source.id()).get(link.fieldId());
            DatasetLookup.Field groupField = fieldsBySource.get(group.sourceId()).get(group.fieldId());
            String label = "来源“" + source.name() + "”到 " + nameOf(cell) + " 的关联";
            ReportInvalidReason reason = null;
            String message = null;
            if (field == null) {
                reason = ReportInvalidReason.FIELD_NOT_FOUND;
                message = label + "：字段不属于该数据集，请重新选择";
            } else if (field.dataType() == DataType.UNKNOWN) {
                reason = ReportInvalidReason.FIELD_TYPE_UNSUPPORTED;
                message = label + "：字段是未知类型，报表不支持未知类型字段";
            } else if (groupField != null && groupField.dataType() != DataType.UNKNOWN
                    && groupField.dataType() != field.dataType()) {
                // Otherwise the cell has a problem of its own.
                reason = ReportInvalidReason.LINK_TYPE_MISMATCH;
                message = label + "：字段类型是 " + field.dataType() + "，" + nameOf(cell) + " 的字段类型是 "
                        + groupField.dataType() + "，必须相同，请换一个字段";
            }
            if (reason != null) {
                problems.add(new ReportProblem(sourcePath + ".links[" + sent.link(source, link) + "].fieldId", null,
                        reason == ReportInvalidReason.LINK_TYPE_MISMATCH ? cell.id() : null, source.id(), reason,
                        message));
            }
        }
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

    private static void checkStep5(List<Cell> ordered, Map<Axis, Map<String, Cell>> directParents,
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

    private static ReportProblem checkCellStep5(Cell cell, Map<Axis, Map<String, Cell>> directParents,
            String basePath) {
        String name = nameOf(cell);
        Content content = cell.content();

        // 1. EXPAND_INVALID
        String expandMessage = switch (content) {
            case Group ignored when cell.expand() == null -> " 是分组格，必须设置扩展方向，请选择向下或向右";
            case Detail ignored when cell.expand() != Expand.DOWN -> " 是明细格，只能向下扩展，请把扩展方向设为向下";
            case Group ignored -> null;
            case Detail ignored -> null;
            default -> cell.expand() == null ? null : " 不能扩展，请取消扩展方向";
        };
        if (expandMessage != null) {
            return cellProblem(basePath + ".expand", cell, null, ReportInvalidReason.EXPAND_INVALID,
                    name + expandMessage);
        }

        // 2. SORT_REQUIRED
        if (content instanceof Detail detail && detail.sorts().isEmpty()) {
            return cellProblem(basePath + ".content.sorts", cell, null, ReportInvalidReason.SORT_REQUIRED,
                    name + " 是明细格，至少需要 1 个排序键，请添加排序键");
        }

        // 3. CROSS_PARENT, before the next ones: it holds whatever the parent is. A default is never of the wrong direction.
        Cell detailAncestor = Parents.firstDetailAncestor(cell, directParents.get(Axis.ROWS));
        Axis own = ownAxis(cell, detailAncestor != null);
        if (own != null) {
            Axis cross = own.other();
            Cell parent = directParents.get(cross).get(cell.id());
            if (parent != null) {
                return cellProblem(basePath + "." + cross.parentKey(), cell, parent.id(),
                        ReportInvalidReason.CROSS_PARENT, name + ownAxisLabel(cell, own) + "，不能设置"
                                + cross.parentLabel() + "，请把" + cross.parentLabel() + "设为无");
            }
        }

        // 4. PARENT_DIRECTION
        for (Axis axis : Axis.values()) {
            Cell parent = directParents.get(axis).get(cell.id());
            if (parent != null && !axis.expands(parent)) {
                return cellProblem(basePath + "." + axis.parentKey(), cell, parent.id(),
                        ReportInvalidReason.PARENT_DIRECTION, name + " 的" + axis.parentLabel() + " " + nameOf(parent)
                                + " 不是" + axis.directionLabel() + "扩展的格子，请改选" + axis.directionLabel()
                                + "扩展的格子或设为无");
            }
        }

        // 5. PARENT_CYCLE
        for (Axis axis : Axis.values()) {
            if (inCycle(axis, cell, directParents.get(axis))) {
                return cellProblem(basePath + "." + axis.parentKey(), cell, null, ReportInvalidReason.PARENT_CYCLE,
                        name + " 的" + axis.parentLabel() + "形成了循环引用，请修改" + axis.parentLabel());
            }
        }

        // 6. UNDER_DETAIL (GROUP, DETAIL or AGGREGATE with a DETAIL ancestor, excluding self; VALUE: with one of another
        // source)
        if (detailAncestor != null
                && (content instanceof Group || content instanceof Detail || content instanceof Aggregate)) {
            String kind = content instanceof Group ? "分组" : content instanceof Detail ? "明细" : "汇总";
            return cellProblem(basePath + ".leftParent", cell, detailAncestor.id(), ReportInvalidReason.UNDER_DETAIL,
                    name + " 在明细格 " + nameOf(detailAncestor) + " 下面，不能放" + kind + "，请修改左父格或改用取值");
        }
        if (detailAncestor != null && content instanceof ReportTemplate.Value value
                && !value.sourceId().equals(((Detail) detailAncestor.content()).sourceId())) {
            return cellProblem(basePath + ".leftParent", cell, detailAncestor.id(), ReportInvalidReason.UNDER_DETAIL,
                    name + " 在明细格 " + nameOf(detailAncestor) + " 下面，只能取同一个来源的字段，请换字段或修改左父格");
        }
        return null;
    }

    /**
     * The only axis along which the cell may have parents and be in a block, or {@code null} when both are fine: rows and
     * columns must not depend on each other. A {@code VALUE} below a {@code DETAIL} belongs to its rows.
     */
    private static Axis ownAxis(Cell cell, boolean underDetail) {
        if (cell.expand() != null) {
            return cell.expand() == Expand.DOWN ? Axis.ROWS : Axis.COLUMNS;
        }
        return underDetail && cell.content() instanceof ReportTemplate.Value ? Axis.ROWS : null;
    }

    private static String ownAxisLabel(Cell cell, Axis own) {
        return cell.expand() == null ? " 是明细行里的取值" : " " + own.directionLabel() + "扩展";
    }

    private static boolean inCycle(Axis axis, Cell start, Map<String, Cell> directParents) {
        Set<String> visited = new HashSet<>();
        Cell cursor = directParents.get(start.id());
        while (cursor != null && axis.expands(cursor)) {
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

    // ---- step 6 ------------------------------------------------------------------------------------

    private static void checkStep6(ReportTemplate template, List<Cell> ordered, Parents parents,
            Map<String, Integer> originalIndices) {
        Map<String, Source> sources = new HashMap<>(template.sources().size() * 2);
        template.sources().forEach(source -> sources.put(source.id(), source));
        List<ReportProblem> problems = new ArrayList<>();
        for (Cell cell : ordered) {
            ReportProblem problem = checkCellStep6(cell, parents, sources, cellPath(cell, originalIndices));
            if (problem != null) {
                problems.add(problem);
            }
        }
        if (!problems.isEmpty()) {
            throw ReportInvalidDetails.exception(problems);
        }
    }

    private static ReportProblem checkCellStep6(Cell cell, Parents parents, Map<String, Source> sources,
            String basePath) {
        String name = nameOf(cell);

        // 1. CROSS_PARENT: in the lines of a block of the other direction, with or without being its child.
        boolean underDetail = parents.anchors(Axis.ROWS, cell.id()).stream()
                .anyMatch(anchor -> anchor != cell && anchor.content() instanceof Detail);
        Axis own = ownAxis(cell, underDetail);
        if (own != null) {
            Axis cross = own.other();
            Block block = firstBlock(cross, parents, b -> b.overlaps(cross.first(cell), cross.last(cell)));
            if (block != null) {
                return cellProblem(basePath, cell, block.expander().id(), ReportInvalidReason.CROSS_PARENT,
                        name + ownAxisLabel(cell, own) + "，不能放在 " + nameOf(block.expander()) + " "
                                + cross.directionLabel() + "展开的" + cross.unitLabel() + "里，请移到这些"
                                + cross.unitLabel() + "以外");
            }
        }

        // 2. MERGE_CROSSES_BLOCK: a block that is not all in the merged cell, nor the merged cell in it, nor apart.
        if (cell.manuallyMerged()) {
            Block block = firstInBothAxes(axis -> firstBlock(axis, parents,
                    b -> b.overlaps(axis.first(cell), axis.last(cell)) && !b.contains(axis.first(cell), axis.last(cell))
                            && !b.isWithin(axis.first(cell), axis.last(cell))));
            if (block != null) {
                Axis axis = Axis.ROWS.expands(block.expander()) ? Axis.ROWS : Axis.COLUMNS;
                return cellProblem(basePath, cell, block.expander().id(), ReportInvalidReason.MERGE_CROSSES_BLOCK,
                        name + " 合并的范围只占了 " + nameOf(block.expander()) + " " + axis.directionLabel() + "展开的一部分"
                                + axis.unitLabel() + "，请改成包含这些" + axis.unitLabel() + "的全部，或都在其中，或都在外面");
            }
        }

        // 3. PARENT_REQUIRED: a merged cell with a whole block in it is around the block, not in it.
        if (!(cell.content() instanceof Text)) {
            Block block = firstInBothAxes(axis -> !parents.anchors(axis, cell.id()).isEmpty() ? null
                    : firstBlock(axis, parents, b -> b.contains(axis.first(cell), axis.last(cell))
                            && !(cell.manuallyMerged() && b.isWithin(axis.first(cell), axis.last(cell)))));
            if (block != null) {
                Axis axis = Axis.ROWS.expands(block.expander()) ? Axis.ROWS : Axis.COLUMNS;
                return cellProblem(basePath + "." + axis.parentKey(), cell, block.expander().id(),
                        ReportInvalidReason.PARENT_REQUIRED, name + " 位于 " + nameOf(block.expander()) + " 展开的"
                                + axis.unitLabel() + "里，必须设置" + axis.parentLabel() + "，请把" + axis.parentLabel()
                                + "设到该块内或移到块外");
            }
        }

        // 4. LINK_MISSING: the first of its groups that its source has no link to.
        if (cell.content() instanceof Bound bound) {
            Source source = sources.get(bound.sourceId());
            for (Cell group : LinkedGroup.foreignGroups(cell, bound, parents)) {
                if (source.linkTo(group.id()) == null) {
                    return new ReportProblem(basePath, cell.id(), group.id(), source.id(),
                            ReportInvalidReason.LINK_MISSING, name + " 随 " + nameOf(group) + " 重复，但它的来源“"
                                    + source.name() + "”没有关联到 " + nameOf(group) + "，请给来源“" + source.name()
                                    + "”选一个字段对应 " + nameOf(group));
                }
            }
        }
        return null;
    }

    /** The earliest by the position of its expander, {@code null} when there is none. */
    private static Block firstBlock(Axis axis, Parents parents, Predicate<Block> condition) {
        for (Block block : parents.blocks(axis)) {
            if (condition.test(block)) {
                return block;
            }
        }
        return null;
    }

    private static Block firstInBothAxes(Function<Axis, Block> firstInAxis) {
        Block byRows = firstInAxis.apply(Axis.ROWS);
        Block byColumns = firstInAxis.apply(Axis.COLUMNS);
        if (byRows == null || byColumns == null) {
            return byRows == null ? byColumns : byRows;
        }
        return Parents.BY_POSITION.compare(byRows.expander(), byColumns.expander()) <= 0 ? byRows : byColumns;
    }

    // ---- step 7 ------------------------------------------------------------------------------------

    private static void checkStep7(ReportTemplate template, List<Cell> ordered, Parents parents,
            Map<Long, DatasetLookup.Dataset> datasets, Map<String, Integer> originalIndices) {
        Map<String, ReportProblem> problemsByCell = new HashMap<>();

        // 1. BLOCKS_OVERLAP: two expanders with the same direct parent whose blocks overlap but are not identical.
        for (Axis axis : Axis.values()) {
            List<Block> blocks = parents.blocks(axis);
            for (int j = 1; j < blocks.size(); j++) {
                Block later = blocks.get(j);
                Cell laterParent = parents.parent(axis, later.expander().id());
                for (int i = 0; i < j; i++) {
                    Block earlier = blocks.get(i);
                    if (sameCell(laterParent, parents.parent(axis, earlier.expander().id()))
                            && blocksOverlap(earlier, later)) {
                        String unit = axis.unitLabel();
                        problemsByCell.put(later.expander().id(), cellProblem(
                                cellPath(later.expander(), originalIndices), later.expander(), earlier.expander().id(),
                                ReportInvalidReason.BLOCKS_OVERLAP, nameOf(later.expander()) + " 和 "
                                        + nameOf(earlier.expander()) + " 两个块占的模板" + unit + "不一致且有重叠，请补齐空文字格使"
                                        + unit + "数相同，或分开放在不同" + unit));
                        break;
                    }
                }
            }
        }

        // 2. CELLS_OVERLAP: two cells that may expand to the same result row and the same result column.
        for (int j = 1; j < ordered.size(); j++) {
            Cell later = ordered.get(j);
            if (problemsByCell.containsKey(later.id())) {
                continue;
            }
            for (int i = 0; i < j; i++) {
                Cell earlier = ordered.get(i);
                if (parents.mayShareLine(Axis.COLUMNS, earlier, later)
                        && parents.mayShareLine(Axis.ROWS, earlier, later)) {
                    problemsByCell.put(later.id(), cellProblem(cellPath(later, originalIndices), later, earlier.id(),
                            ReportInvalidReason.CELLS_OVERLAP, nameOf(later) + " 会和 " + nameOf(earlier)
                                    + " 展开的行、列重叠，请调整左父格、上父格或移到其他位置"));
                    break;
                }
            }
        }

        ReportProblem header = checkHeader(template.page(), parents, ordered);
        if (header != null || !problemsByCell.isEmpty()) {
            List<ReportProblem> sorted = new ArrayList<>(problemsByCell.size() + 1);
            if (header != null) {
                sorted.add(header);
            }
            for (Cell cell : ordered) {
                ReportProblem problem = problemsByCell.get(cell.id());
                if (problem != null) {
                    sorted.add(problem);
                }
            }
            throw ReportInvalidDetails.exception(sorted);
        }

        // 3. Query count limit (架构 §2.15.4).
        if (queryCount(template, parents, datasets) > MAX_QUERIES) {
            throw ReportTooLargeDetails.exception(Limit.QUERIES, MAX_QUERIES,
                    "报表需要执行的查询超过 " + MAX_QUERIES + " 条，请减少来源、分组层级或独立的汇总块");
        }
    }

    private static ReportProblem checkHeader(ReportTemplate.Page page, Parents parents, List<Cell> ordered) {
        if (page == null || page.headerRows() == null || page.headerRows().mode() != ReportTemplate.HeaderRows.Mode.ROWS) {
            return null;
        }
        ReportTemplate.HeaderRows rows = page.headerRows();
        Block block = firstBlock(Axis.ROWS, parents, b -> b.overlaps(rows.from(), rows.to()));
        for (Cell cell : ordered) {
            if (block != null && cell.equals(block.expander())) {
                return cellProblem("page.headerRows", cell, null, ReportInvalidReason.HEADER_ROWS_INVALID,
                        "表头不能包含 " + nameOf(cell) + " 向下扩展的行，请调整表头范围");
            }
            if (rows.cuts(cell)) {
                return cellProblem("page.headerRows", cell, null, ReportInvalidReason.HEADER_ROWS_INVALID,
                        "合并格 " + nameOf(cell) + " 跨越了表头边界，请调整表头范围");
            }
        }
        return null;
    }

    private static boolean blocksOverlap(Block a, Block b) {
        boolean same = a.first() == b.first() && a.last() == b.last();
        return !same && a.overlaps(b.first(), b.last());
    }

    /**
     * Number of SQL queries this template will execute: of all sources, and to match texts between them (架构 §2.15.4,
     * §2.15.10).
     */
    static int queryCount(ReportTemplate template, Parents parents, Map<Long, DatasetLookup.Dataset> datasets) {
        Map<String, List<Cell>> boundBySource = new LinkedHashMap<>();
        for (Cell cell : template.cells()) {
            if (cell.content() instanceof Bound bound) {
                boundBySource.computeIfAbsent(bound.sourceId(), ignored -> new ArrayList<>()).add(cell);
            }
        }
        int total = LinkedGroup.alignmentQueries(LinkedGroup.of(template, parents), datasets);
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
                case Text ignored -> {
                    // unreachable for bound cells
                }
                case Formula ignored -> {
                    // unreachable for bound cells: a formula queries nothing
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

    // ---- step 10 -----------------------------------------------------------------------------------

    private static void checkStep10(List<Cell> ordered, Map<String, DataType> types,
            Map<String, Integer> originalIndices) {
        List<ReportProblem> problems = new ArrayList<>();
        for (Cell cell : ordered) {
            if (cell.conditions().isEmpty()) {
                continue;
            }
            String path = cellPath(cell, originalIndices) + ".conditions";
            DataType type = types.get(cell.id());
            if (!type.isNumeric() && type != DataType.STRING) {
                problems.add(cellProblem(path, cell, null, ReportInvalidReason.CONDITION_NOT_ALLOWED, nameOf(cell) + " 是"
                        + (type == DataType.BOOLEAN ? "布尔" : "日期") + "格，不能设置条件格式，只有数字格和文字格可以"));
                continue;
            }
            for (int i = 0; i < cell.conditions().size(); i++) {
                ReportProblem problem = checkConditionStep10(cell, i, type.isNumeric(), path + "[" + i + "]");
                if (problem != null) {
                    problems.add(problem);
                    break;
                }
            }
        }
        if (!problems.isEmpty()) {
            throw ReportInvalidDetails.exception(problems);
        }
    }

    private static ReportProblem checkConditionStep10(Cell cell, int index, boolean numeric, String path) {
        Condition condition = cell.conditions().get(index);
        ConditionOperator operator = condition.operator();
        List<Object> values = condition.values();
        String name = nameOf(cell) + " 的第 " + (index + 1) + " 条条件：";
        if (!(numeric ? operator.isForNumbers() : operator.isForTexts())) {
            return cellProblem(path + ".operator", cell, null, ReportInvalidReason.CONDITION_OPERATOR_NOT_ALLOWED, name
                    + (numeric ? "数字格" : "文字格") + "不能用“" + operator.label() + "”，请换一种比较方式");
        }
        if (values.size() != operator.valueCount()) {
            return cellProblem(path + ".values", cell, null, ReportInvalidReason.CONDITION_VALUE_INVALID,
                    name + "“" + operator.label() + "”" + (operator.valueCount() == 0 ? "不能填条件值"
                            : "要填 " + operator.valueCount() + " 个条件值"));
        }
        for (int i = 0; i < values.size(); i++) {
            String wrong = numeric ? wrongNumber(values.get(i)) : wrongText(values.get(i));
            if (wrong != null) {
                return cellProblem(path + ".values[" + i + "]", cell, null, ReportInvalidReason.CONDITION_VALUE_INVALID,
                        name + wrong);
            }
        }
        if (operator == ConditionOperator.BETWEEN
                && ((BigDecimal) values.get(0)).compareTo((BigDecimal) values.get(1)) > 0) {
            return cellProblem(path + ".values", cell, null, ReportInvalidReason.CONDITION_VALUE_INVALID,
                    name + "“介于”的第一个值不能大于第二个");
        }
        return null;
    }

    /** {@code null} when it is right. What a browser reads and writes back unchanged; whole numbers may be longer. */
    private static String wrongNumber(Object value) {
        if (!(value instanceof BigDecimal number)) {
            return "数字格的条件值必须是数字";
        }
        BigDecimal stripped = number.stripTrailingZeros();
        if (stripped.scale() > MAX_CONDITION_DECIMALS) {
            return "条件值最多 " + MAX_CONDITION_DECIMALS + " 位小数";
        }
        return stripped.scale() > 0 && stripped.precision() > MAX_CONDITION_DIGITS
                ? "带小数的条件值最多 " + MAX_CONDITION_DIGITS + " 位有效数字" : null;
    }

    private static String wrongText(Object value) {
        if (!(value instanceof String text)) {
            return "文字格的条件值必须是文字";
        }
        return text.isEmpty() ? "条件值不能是空的，要找没有内容的格子请用“为空”" : null;
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private static boolean sameCell(Cell a, Cell b) {
        if (a == null || b == null) {
            return a == b;
        }
        return a.id().equals(b.id());
    }

    private static String nameOf(Cell cell) {
        return TemplateParser.cellName(cell.row(), cell.column());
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
