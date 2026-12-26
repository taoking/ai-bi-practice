package org.aibi.report.render;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.type.JsonNumbers;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.SpecValidator;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.DateOffset;
import org.aibi.report.template.ReportTemplate.DateOffsetUnit;
import org.aibi.report.template.ReportTemplate.Filter;
import org.aibi.report.template.ReportTemplate.FixedDefault;
import org.aibi.report.template.ReportTemplate.LiteralPart;
import org.aibi.report.template.ReportTemplate.Parameter;
import org.aibi.report.template.ReportTemplate.ParameterPart;
import org.aibi.report.template.ReportTemplate.ParameterType;
import org.aibi.report.template.ReportTemplate.ParameterValueType;
import org.aibi.report.template.ReportTemplate.RelativeDefault;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTemplate.Text;
import org.aibi.report.template.ReportTemplate.TextPart;
import org.aibi.report.template.TemplateValidator;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.BooleanNode;
import tools.jackson.databind.node.DecimalNode;
import tools.jackson.databind.node.LongNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.StringNode;

/**
 * Resolves runtime report parameter values (CR-008 §6.1, openapi {@code ReportParameterValues}, 架构 §2.15.4):
 * <ol>
 *   <li>Refuses unknown parameter IDs ({@code code = NOT_FOUND}).</li>
 *   <li>Applies {@code FIXED} / {@code RELATIVE} defaults when omitted, relative ones from the caller's {@code today};
 *       explicit {@code null}, {@code []} or {@code [null, null]} clears the parameter without applying defaults.</li>
 *   <li>Enforces {@code required}, scalar/list/date/month validation, and expands parameterized source filters
 *       (including {@code dateOffset} with 0001～9999 year bounds).</li>
 * </ol>
 * {@link #interpolateTexts} then builds the {@code TEXT} cells that declare {@code parts}. It is a separate step because
 * the texts can be large: the caller must hold a {@link ReportSlots} lease by then.
 */
public final class ParameterResolver {

    static final String CODE_NOT_FOUND = "NOT_FOUND";
    private static final int MAX_MULTI_VALUES = 1000;

    private ParameterResolver() {
    }

    /** Checked parameter values by parameter ID, and the filters they give by source ID. */
    public record Resolved(
            Map<String, Object> values,
            Map<String, List<ReportQuery.Filter>> sourceFilters) {

        /** Leaves the values out: they must not reach a log (架构 §2.10). */
        @Override
        public String toString() {
            return "Resolved[parameterIds=" + values.keySet() + ", sourceFilters=" + sourceFilters + "]";
        }
    }

    /** A validated date range with at least one non-null bound and {@code start <= end} when both are present. */
    public record DateRange(LocalDate start, LocalDate end) {
    }

    /**
     * Resolves {@code rawParams} against a validated {@code template}.
     *
     * @param rawParams request {@code parameters} map, or {@code null} when omitted
     * @param today     the current date in the {@link org.aibi.common.time.ServerTimeZone} (架构 §2.8.6)
     * @throws ValidationFailedException 400 {@code VALIDATION_FAILED} on any parameter validation or offset range error
     */
    public static Resolved resolve(ReportTemplate template, Map<Long, DatasetLookup.Dataset> datasets,
            Map<String, JsonNode> rawParams, LocalDate today) {
        Objects.requireNonNull(template, "template");
        Objects.requireNonNull(datasets, "datasets");
        Objects.requireNonNull(today, "today");

        Map<String, JsonNode> input = rawParams == null ? Map.of() : rawParams;
        List<FieldErrorItem> errors = new ArrayList<>();

        Map<String, Parameter> paramsById = new LinkedHashMap<>(template.parameters().size() * 2);
        for (Parameter param : template.parameters()) {
            paramsById.put(param.id(), param);
        }

        // 1. Unknown parameter IDs.
        for (String key : input.keySet()) {
            if (!paramsById.containsKey(key)) {
                errors.add(new FieldErrorItem("parameters." + key, CODE_NOT_FOUND, "报表不存在参数“" + key + "”"));
            }
        }

        // 2. Resolve each declared parameter in template order.
        Map<String, Object> values = new LinkedHashMap<>(template.parameters().size() * 2);
        for (Parameter param : template.parameters()) {
            String field = "parameters." + param.id();
            ParameterValueType valueType = effectiveValueType(param, datasets);
            int beforeErrors = errors.size();
            Object resolvedValue;
            if (!input.containsKey(param.id())) {
                resolvedValue = resolveDefault(param, valueType, today, field, errors);
            } else {
                resolvedValue = parseInput(param, valueType, input.get(param.id()), field, errors);
            }
            if (errors.size() == beforeErrors && resolvedValue == null && param.required()) {
                errors.add(new FieldErrorItem(field, FieldErrorItem.REQUIRED, "请填写必填参数“" + param.name() + "”"));
            }
            values.put(param.id(), resolvedValue);
        }

        // 3. Expand source filters (checking dateOffset year bounds even if earlier parameters had no errors).
        Map<String, List<ReportQuery.Filter>> sourceFilters = new LinkedHashMap<>(template.sources().size() * 2);
        for (int s = 0; s < template.sources().size(); s++) {
            Source source = template.sources().get(s);
            List<ReportQuery.Filter> expanded = new ArrayList<>(source.filters().size());
            for (int f = 0; f < source.filters().size(); f++) {
                Filter filter = source.filters().get(f);
                String path = "sources[" + s + "].filters[" + f + "]";
                if (filter.parameterId() == null) {
                    expanded.add(toFixedQueryFilter(path, filter));
                } else {
                    Parameter param = paramsById.get(filter.parameterId());
                    Object paramValue = values.get(filter.parameterId());
                    if (param != null && paramValue != null) {
                        ReportQuery.Filter qf = expandParameterizedFilter(path, filter, param, paramValue, errors);
                        if (qf != null) {
                            expanded.add(qf);
                        }
                    }
                }
            }
            sourceFilters.put(source.id(), List.copyOf(expanded));
        }

        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }

        return new Resolved(values, Map.copyOf(sourceFilters));
    }

    /**
     * The text of every {@code TEXT} cell with {@code parts}, by cell ID. Stops before the texts together exceed
     * {@link ResultTextBudget#MAX}, so memory use stays within that bound.
     *
     * @throws org.aibi.common.error.ApiException 422 {@code REPORT_TOO_LARGE} ({@code RESULT_TEXT_LENGTH})
     */
    public static Map<String, String> interpolateTexts(ReportTemplate template, Resolved resolved) {
        Map<String, Parameter> paramsById = new HashMap<>(template.parameters().size() * 2);
        for (Parameter param : template.parameters()) {
            paramsById.put(param.id(), param);
        }
        ResultTextBudget budget = new ResultTextBudget();
        Map<String, String> texts = new HashMap<>();
        for (Cell cell : template.cells()) {
            if (cell.content() instanceof Text text && !text.parts().isEmpty()) {
                texts.put(cell.id(), interpolate(text.parts(), paramsById, resolved.values(), budget));
            }
        }
        return Map.copyOf(texts);
    }

    // ---- defaults ----------------------------------------------------------------------------------

    private static Object resolveDefault(Parameter param, ParameterValueType valueType, LocalDate today,
            String field, List<FieldErrorItem> errors) {
        if (param.defaultValue() == null) {
            return null;
        }
        if (param.defaultValue() instanceof RelativeDefault rel) {
            return resolveRelative(param, rel, today, field, errors);
        }
        FixedDefault fixed = (FixedDefault) param.defaultValue();
        Object value = fixed.value();
        return switch (param.type()) {
            case SINGLE_SELECT -> coerceScalarObject(value, valueType);
            case MULTI_SELECT -> {
                List<?> raw = (List<?>) value;
                List<Object> list = new ArrayList<>(raw.size());
                for (Object item : raw) {
                    list.add(coerceScalarObject(item, valueType));
                }
                yield List.copyOf(list);
            }
            case DATE_RANGE -> {
                List<?> raw = (List<?>) value;
                LocalDate start = raw.get(0) == null ? null : TemplateValidator.parseStrictDate((String) raw.get(0));
                LocalDate end = raw.get(1) == null ? null : TemplateValidator.parseStrictDate((String) raw.get(1));
                yield new DateRange(start, end);
            }
            case MONTH -> TemplateValidator.parseStrictMonth((String) value);
        };
    }

    private static Object resolveRelative(Parameter param, RelativeDefault rel, LocalDate today, String field,
            List<FieldErrorItem> errors) {
        YearMonth thisMonth = YearMonth.from(today);
        if (param.type() == ParameterType.MONTH) {
            YearMonth result = switch (rel.preset()) {
                case THIS_MONTH -> thisMonth;
                case LAST_MONTH -> thisMonth.minusMonths(1);
                default -> throw new IllegalStateException("Unsupported relative preset for MONTH: " + rel.preset());
            };
            if (!yearInRange(result.getYear())) {
                errors.add(new FieldErrorItem(field, FieldErrorItem.RANGE,
                        "参数“" + param.name() + "”的相对默认值超出允许的年份范围（0001～9999）"));
                return null;
            }
            return result;
        }
        LocalDate start;
        LocalDate end;
        switch (rel.preset()) {
            case TODAY -> {
                start = today;
                end = today;
            }
            case YESTERDAY -> {
                start = today.minusDays(1);
                end = start;
            }
            case THIS_MONTH -> {
                start = thisMonth.atDay(1);
                end = thisMonth.atEndOfMonth();
            }
            case LAST_MONTH -> {
                YearMonth prev = thisMonth.minusMonths(1);
                start = prev.atDay(1);
                end = prev.atEndOfMonth();
            }
            case THIS_YEAR -> {
                start = LocalDate.of(today.getYear(), 1, 1);
                end = LocalDate.of(today.getYear(), 12, 31);
            }
            case LAST_YEAR -> {
                int prevYear = today.getYear() - 1;
                if (!yearInRange(prevYear)) {
                    errors.add(new FieldErrorItem(field, FieldErrorItem.RANGE,
                            "参数“" + param.name() + "”的相对默认值超出允许的年份范围（0001～9999）"));
                    return null;
                }
                start = LocalDate.of(prevYear, 1, 1);
                end = LocalDate.of(prevYear, 12, 31);
            }
            case LAST_7_DAYS -> {
                start = today.minusDays(6);
                end = today;
            }
            case LAST_30_DAYS -> {
                start = today.minusDays(29);
                end = today;
            }
            default -> throw new IllegalStateException("Unexpected relative preset: " + rel.preset());
        }
        if (!yearInRange(start.getYear()) || !yearInRange(end.getYear())) {
            errors.add(new FieldErrorItem(field, FieldErrorItem.RANGE,
                    "参数“" + param.name() + "”的相对默认值超出允许的年份范围（0001～9999）"));
            return null;
        }
        return new DateRange(start, end);
    }

    // ---- parsing submitted values ------------------------------------------------------------------

    private static Object parseInput(Parameter param, ParameterValueType valueType, JsonNode raw, String field,
            List<FieldErrorItem> errors) {
        if (raw == null || raw.isNull()) {
            return null;
        }
        if (raw.isArray() && raw.isEmpty()) {
            return null;
        }
        return switch (param.type()) {
            case SINGLE_SELECT -> parseScalarNode(param, valueType, raw, field, errors);
            case MULTI_SELECT -> parseMultiSelectNode(param, valueType, raw, field, errors);
            case DATE_RANGE -> parseDateRangeNode(param, raw, field, errors);
            case MONTH -> parseMonthNode(param, raw, field, errors);
        };
    }

    private static Object parseScalarNode(Parameter param, ParameterValueType valueType, JsonNode node, String field,
            List<FieldErrorItem> errors) {
        if (node.isArray() || node.isObject() || node.isNull()) {
            errors.add(new FieldErrorItem(field, FieldErrorItem.TYPE_MISMATCH,
                    "参数“" + param.name() + "”的值类型不正确"));
            return null;
        }
        return switch (valueType) {
            case STRING -> {
                if (!node.isString()) {
                    errors.add(new FieldErrorItem(field, FieldErrorItem.TYPE_MISMATCH,
                            "参数“" + param.name() + "”必须是文字"));
                    yield null;
                }
                String s = node.asString();
                if (s.indexOf('\u0000') >= 0) {
                    errors.add(new FieldErrorItem(field, FieldErrorItem.PATTERN,
                            "参数“" + param.name() + "”包含不允许的字符"));
                    yield null;
                }
                if (s.length() > SpecValidator.MAX_STRING_VALUE_LENGTH) {
                    errors.add(new FieldErrorItem(field, FieldErrorItem.SIZE,
                            "参数“" + param.name() + "”最多 " + SpecValidator.MAX_STRING_VALUE_LENGTH + " 个字符"));
                    yield null;
                }
                yield s;
            }
            case INTEGER -> {
                if (!JsonNumbers.fitsJsonb(node)) {
                    errors.add(new FieldErrorItem(field, FieldErrorItem.TYPE_MISMATCH,
                            "参数“" + param.name() + "”必须是整数"));
                    yield null;
                }
                try {
                    yield node.decimalValue().longValueExact();
                } catch (ArithmeticException e) {
                    errors.add(new FieldErrorItem(field, FieldErrorItem.TYPE_MISMATCH,
                            "参数“" + param.name() + "”必须是整数"));
                    yield null;
                }
            }
            case DECIMAL -> {
                if (!JsonNumbers.fitsJsonb(node)) {
                    errors.add(new FieldErrorItem(field, FieldErrorItem.TYPE_MISMATCH,
                            "参数“" + param.name() + "”必须是数字"));
                    yield null;
                }
                yield node.isIntegralNumber() && node.canConvertToLong()
                        ? (Object) node.longValue()
                        : node.decimalValue();
            }
            case BOOLEAN -> {
                if (!node.isBoolean()) {
                    errors.add(new FieldErrorItem(field, FieldErrorItem.TYPE_MISMATCH,
                            "参数“" + param.name() + "”必须是布尔值"));
                    yield null;
                }
                yield node.booleanValue();
            }
        };
    }

    private static List<Object> parseMultiSelectNode(Parameter param, ParameterValueType valueType, JsonNode node,
            String field, List<FieldErrorItem> errors) {
        if (!node.isArray()) {
            errors.add(new FieldErrorItem(field, FieldErrorItem.TYPE_MISMATCH,
                    "多选参数“" + param.name() + "”必须是数组"));
            return null;
        }
        if (node.size() > MAX_MULTI_VALUES) {
            errors.add(new FieldErrorItem(field, FieldErrorItem.SIZE,
                    "多选参数“" + param.name() + "”最多选择 " + MAX_MULTI_VALUES + " 项"));
            return null;
        }
        List<Object> items = new ArrayList<>(node.size());
        int before = errors.size();
        for (int i = 0; i < node.size(); i++) {
            Object parsed = parseScalarNode(param, valueType, node.get(i), field, errors);
            if (errors.size() > before) {
                return null;
            }
            items.add(parsed);
        }
        return List.copyOf(items);
    }

    private static DateRange parseDateRangeNode(Parameter param, JsonNode node, String field,
            List<FieldErrorItem> errors) {
        if (!node.isArray()) {
            errors.add(new FieldErrorItem(field, FieldErrorItem.TYPE_MISMATCH,
                    "日期范围参数“" + param.name() + "”必须是长度为 2 的数组"));
            return null;
        }
        if (node.size() != 2) {
            errors.add(new FieldErrorItem(field, FieldErrorItem.SIZE,
                    "日期范围参数“" + param.name() + "”必须是 [开始日期, 结束日期]"));
            return null;
        }
        JsonNode startNode = node.get(0);
        JsonNode endNode = node.get(1);
        if (startNode.isNull() && endNode.isNull()) {
            return null;
        }
        LocalDate start = parseOptionalDateEndpoint(param, startNode, field, errors);
        if (!startNode.isNull() && start == null) {
            return null;
        }
        LocalDate end = parseOptionalDateEndpoint(param, endNode, field, errors);
        if (!endNode.isNull() && end == null) {
            return null;
        }
        if (start != null && end != null && start.isAfter(end)) {
            errors.add(new FieldErrorItem(field, FieldErrorItem.RANGE,
                    "日期范围参数“" + param.name() + "”的开始日期不能晚于结束日期"));
            return null;
        }
        return new DateRange(start, end);
    }

    private static LocalDate parseOptionalDateEndpoint(Parameter param, JsonNode endpoint, String field,
            List<FieldErrorItem> errors) {
        if (endpoint.isNull()) {
            return null;
        }
        if (!endpoint.isString()) {
            errors.add(new FieldErrorItem(field, FieldErrorItem.TYPE_MISMATCH,
                    "日期范围参数“" + param.name() + "”的日期必须是 YYYY-MM-DD 文字或 null"));
            return null;
        }
        LocalDate parsed = TemplateValidator.parseStrictDate(endpoint.asString());
        if (parsed == null) {
            errors.add(new FieldErrorItem(field, FieldErrorItem.PATTERN,
                    "日期范围参数“" + param.name() + "”的日期必须是合法的 YYYY-MM-DD（0001～9999 年）"));
            return null;
        }
        return parsed;
    }

    private static YearMonth parseMonthNode(Parameter param, JsonNode node, String field,
            List<FieldErrorItem> errors) {
        if (!node.isString()) {
            errors.add(new FieldErrorItem(field, FieldErrorItem.TYPE_MISMATCH,
                    "月份参数“" + param.name() + "”必须是 YYYY-MM 文字"));
            return null;
        }
        YearMonth parsed = TemplateValidator.parseStrictMonth(node.asString());
        if (parsed == null) {
            errors.add(new FieldErrorItem(field, FieldErrorItem.PATTERN,
                    "月份参数“" + param.name() + "”必须是合法的 YYYY-MM（0001～9999 年）"));
            return null;
        }
        return parsed;
    }

    // ---- expanding filters & dateOffset ------------------------------------------------------------

    private static ReportQuery.Filter toFixedQueryFilter(String path, Filter filter) {
        List<JsonNode> values = new ArrayList<>(filter.values().size());
        for (Object v : filter.values()) {
            values.add(toJsonNode(v));
        }
        return new ReportQuery.Filter(filter.fieldId(), filter.operator(), values, path);
    }

    private static ReportQuery.Filter expandParameterizedFilter(String path, Filter filter, Parameter param,
            Object paramValue, List<FieldErrorItem> errors) {
        return switch (param.type()) {
            case SINGLE_SELECT -> new ReportQuery.Filter(filter.fieldId(), filter.operator(),
                    List.of(toJsonNode(paramValue)), path);
            case MULTI_SELECT -> {
                List<?> list = (List<?>) paramValue;
                List<JsonNode> nodes = new ArrayList<>(list.size());
                for (Object item : list) {
                    nodes.add(toJsonNode(item));
                }
                yield new ReportQuery.Filter(filter.fieldId(), filter.operator(), nodes, path);
            }
            case DATE_RANGE -> expandDateRangeFilter(path, filter, param, (DateRange) paramValue, errors);
            case MONTH -> expandMonthFilter(path, filter, param, (YearMonth) paramValue, errors);
        };
    }

    private static ReportQuery.Filter expandDateRangeFilter(String path, Filter filter, Parameter param,
            DateRange range, List<FieldErrorItem> errors) {
        LocalDate start = applyDateOffset(range.start(), filter.dateOffset());
        LocalDate end = applyDateOffset(range.end(), filter.dateOffset());
        if (staysWholeMonths(range, filter.dateOffset())) {
            end = end.withDayOfMonth(end.lengthOfMonth());
        }
        if ((start != null && !yearInRange(start.getYear())) || (end != null && !yearInRange(end.getYear()))) {
            errors.add(new FieldErrorItem("parameters." + param.id(), FieldErrorItem.RANGE,
                    "参数“" + param.name() + "”偏移后的日期超出允许范围（0001～9999 年）"));
            return null;
        }
        if (start != null && end != null) {
            return new ReportQuery.Filter(filter.fieldId(), FilterOperator.BETWEEN,
                    List.of(StringNode.valueOf(formatDate(start)), StringNode.valueOf(formatDate(end))), path);
        }
        if (start != null) {
            return new ReportQuery.Filter(filter.fieldId(), FilterOperator.GTE,
                    List.of(StringNode.valueOf(formatDate(start))), path);
        }
        return new ReportQuery.Filter(filter.fieldId(), FilterOperator.LTE,
                List.of(StringNode.valueOf(formatDate(end))), path);
    }

    private static ReportQuery.Filter expandMonthFilter(String path, Filter filter, Parameter param,
            YearMonth month, List<FieldErrorItem> errors) {
        YearMonth shifted = applyMonthOffset(month, filter.dateOffset());
        if (!yearInRange(shifted.getYear())) {
            errors.add(new FieldErrorItem("parameters." + param.id(), FieldErrorItem.RANGE,
                    "参数“" + param.name() + "”偏移后的月份超出允许范围（0001～9999 年）"));
            return null;
        }
        String firstDay = formatDate(shifted.atDay(1));
        String lastDay = formatDate(shifted.atEndOfMonth());
        return switch (filter.operator()) {
            case BETWEEN -> new ReportQuery.Filter(filter.fieldId(), FilterOperator.BETWEEN,
                    List.of(StringNode.valueOf(firstDay), StringNode.valueOf(lastDay)), path);
            case GTE, LT -> new ReportQuery.Filter(filter.fieldId(), filter.operator(),
                    List.of(StringNode.valueOf(firstDay)), path);
            case LTE, GT -> new ReportQuery.Filter(filter.fieldId(), filter.operator(),
                    List.of(StringNode.valueOf(lastDay)), path);
            default -> throw new IllegalStateException("Unexpected MONTH operator: " + filter.operator());
        };
    }

    /**
     * Whole months stay whole when shifted by months or years: June minus one month is all of May, not May 1 to 30.
     * Decided by the range before the offset.
     */
    private static boolean staysWholeMonths(DateRange range, DateOffset offset) {
        return offset != null && offset.unit() != DateOffsetUnit.DAY && range.start() != null && range.end() != null
                && range.start().getDayOfMonth() == 1
                && range.end().getDayOfMonth() == range.end().lengthOfMonth();
    }

    private static LocalDate applyDateOffset(LocalDate date, DateOffset offset) {
        if (date == null || offset == null || offset.amount() == 0) {
            return date;
        }
        return switch (offset.unit()) {
            case DAY -> date.plusDays(offset.amount());
            case MONTH -> date.plusMonths(offset.amount());
            case YEAR -> date.plusYears(offset.amount());
        };
    }

    private static YearMonth applyMonthOffset(YearMonth month, DateOffset offset) {
        if (offset == null || offset.amount() == 0) {
            return month;
        }
        return switch (offset.unit()) {
            case MONTH -> month.plusMonths(offset.amount());
            case YEAR -> month.plusYears(offset.amount());
            case DAY -> throw new IllegalStateException("DAY offset is not allowed on MONTH parameter");
        };
    }

    // ---- text interpolation (openapi ReportTextParameterPart) --------------------------------------

    private static String interpolate(List<TextPart> parts, Map<String, Parameter> paramsById,
            Map<String, Object> values, ResultTextBudget budget) {
        StringBuilder sb = new StringBuilder();
        for (TextPart part : parts) {
            switch (part) {
                case LiteralPart lit -> append(sb, lit.text(), budget);
                case ParameterPart ref -> appendParameterValue(sb, paramsById.get(ref.parameterId()),
                        values.get(ref.parameterId()), budget);
            }
        }
        return sb.toString();
    }

    /** Counts before appending; a piece is a separator, a literal or one value, so about 2000 characters at most. */
    private static void append(StringBuilder sb, String piece, ResultTextBudget budget) {
        budget.add(piece.length());
        sb.append(piece);
    }

    private static void appendParameterValue(StringBuilder sb, Parameter param, Object value,
            ResultTextBudget budget) {
        if (param == null || value == null) {
            return;
        }
        switch (param.type()) {
            case SINGLE_SELECT -> append(sb, formatScalar(value), budget);
            case MULTI_SELECT -> {
                boolean first = true;
                for (Object item : (List<?>) value) {
                    if (!first) {
                        append(sb, "、", budget);
                    }
                    first = false;
                    append(sb, formatScalar(item), budget);
                }
            }
            case DATE_RANGE -> append(sb, formatDateRange((DateRange) value), budget);
            case MONTH -> append(sb, formatMonth((YearMonth) value), budget);
        }
    }

    private static String formatDateRange(DateRange range) {
        if (range.start() != null && range.end() != null) {
            return formatDate(range.start()) + " ~ " + formatDate(range.end());
        }
        return range.start() != null ? formatDate(range.start()) + " 起" : "至 " + formatDate(range.end());
    }

    private static String formatScalar(Object value) {
        return switch (value) {
            case Boolean b -> formatBoolean(b);
            case BigDecimal d -> d.toPlainString();
            default -> value.toString();
        };
    }

    /** As the page shows a boolean cell. */
    static String formatBoolean(boolean value) {
        return value ? "是" : "否";
    }

    private static String formatDate(LocalDate date) {
        return String.format("%04d-%02d-%02d", date.getYear(), date.getMonthValue(), date.getDayOfMonth());
    }

    private static String formatMonth(YearMonth ym) {
        return String.format("%04d-%02d", ym.getYear(), ym.getMonthValue());
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private static ParameterValueType effectiveValueType(Parameter param, Map<Long, DatasetLookup.Dataset> datasets) {
        if (param.type() != ParameterType.SINGLE_SELECT && param.type() != ParameterType.MULTI_SELECT) {
            return null;
        }
        if (param.valueType() != null) {
            return param.valueType();
        }
        if (param.optionSource() != null) {
            DatasetLookup.Dataset ds = datasets.get(param.optionSource().datasetId());
            if (ds != null) {
                for (DatasetLookup.Field f : ds.fields()) {
                    if (f.id() == param.optionSource().fieldId()) {
                        ParameterValueType inferred = TemplateValidator.toParameterValueType(f.dataType());
                        if (inferred != null) {
                            return inferred;
                        }
                    }
                }
            }
        }
        return ParameterValueType.STRING;
    }

    private static Object coerceScalarObject(Object value, ParameterValueType valueType) {
        if (valueType == ParameterValueType.INTEGER && value instanceof BigDecimal d) {
            return d.longValueExact();
        }
        return value;
    }

    private static boolean yearInRange(int year) {
        return year >= 1 && year <= 9999;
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
}
