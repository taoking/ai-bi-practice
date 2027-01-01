package org.aibi.report.template;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import org.aibi.common.type.JsonNumbers;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.SortDirection;
import org.aibi.report.formula.FormulaParser;
import org.aibi.report.formula.FormulaSyntaxException;
import org.aibi.report.template.ReportTemplate.CellStyle;
import org.aibi.report.template.ReportTemplate.ColumnWidth;
import org.aibi.report.template.ReportTemplate.Condition;
import org.aibi.report.template.ReportTemplate.ConditionOperator;
import org.aibi.report.template.ReportTemplate.ConditionStyle;
import org.aibi.report.template.ReportTemplate.DateOffset;
import org.aibi.report.template.ReportTemplate.DateOffsetUnit;
import org.aibi.report.template.ReportTemplate.FixedDefault;
import org.aibi.report.template.ReportTemplate.HeaderRows;
import org.aibi.report.template.ReportTemplate.LiteralPart;
import org.aibi.report.template.ReportTemplate.Margins;
import org.aibi.report.template.ReportTemplate.Page;
import org.aibi.report.template.ReportTemplate.NumberFormat;
import org.aibi.report.template.ReportTemplate.NumberFormatType;
import org.aibi.report.template.ReportTemplate.OptionSource;
import org.aibi.report.template.ReportTemplate.Parameter;
import org.aibi.report.template.ReportTemplate.ParameterDefault;
import org.aibi.report.template.ReportTemplate.ParameterPart;
import org.aibi.report.template.ReportTemplate.ParameterType;
import org.aibi.report.template.ReportTemplate.ParameterValueType;
import org.aibi.report.template.ReportTemplate.Parent;
import org.aibi.report.template.ReportTemplate.RelativeDefault;
import org.aibi.report.template.ReportTemplate.RelativePreset;
import org.aibi.report.template.ReportTemplate.SourceLink;
import org.aibi.report.template.ReportTemplate.TextAlign;
import org.aibi.report.template.ReportTemplate.TextPart;
import org.aibi.report.template.ReportTooLargeDetails.Limit;

import tools.jackson.databind.JsonNode;

/**
 * Reads a template from JSON: steps 1 and 2 of the checks (openapi {@code ReportTemplate}, 架构 §2.15.1). A step reports
 * all of its problems, one per cell; the next step runs only when there are none.
 *
 * <ul>
 *   <li>Unknown fields, enum values and content types are refused, not ignored: ignoring them would lose what a later
 *       version adds and show wrong numbers. {@code null} is not the same as leaving a field out.</li>
 *   <li>Left to step 4, as openapi names {@code VALUE_COUNT}, {@code VALUE_TYPE_MISMATCH},
 *       {@code PARAMETER_TYPE_MISMATCH} and {@code OFFSET_NOT_ALLOWED} for them: how many filters and filter values
 *       there are, what fixed default values look like, and parameter/field/offset compatibility.</li>
 *   <li>Left to step 10, which knows the types of the cells: whether a cell may have conditions, with which operators,
 *       and how many values of which type.</li>
 * </ul>
 */
public final class TemplateParser {

    public static final int MAX_ROWS = 200;
    public static final int MAX_COLUMNS = 50;
    public static final int MAX_CELLS = 2000;
    static final int MAX_PARAMETERS = 10;
    static final int MAX_SOURCES = 10;
    /** Of one source. */
    static final int MAX_LINKS = 20;
    /** Against huge requests only; the real limit is that of {@link FormulaParser}. */
    static final int MAX_EXPRESSION_LENGTH = 6600;
    private static final int MAX_SORTS = 3;
    private static final int MAX_NAME_LENGTH = 64;
    /** Of a text cell in Unicode code points. */
    public static final int MAX_TEXT_LENGTH = 1000;
    private static final int MAX_TEXT_PARTS = 50;
    private static final Pattern COLOR = Pattern.compile("#[0-9A-Fa-f]{6}");
    private static final Pattern ITEM_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    /** A name safe to repeat in a path and a message; anything else a client sends as a key may be huge. */
    private static final Pattern PLAIN_KEY = Pattern.compile("\\w{1,64}");

    private final JsonNode root;
    private final Scope template = new Scope("模板", null, null, ReportInvalidDetails.MAX_PROBLEMS);
    private final Scope columnWidths = new Scope("列宽", null, null, ReportInvalidDetails.MAX_PROBLEMS);
    private final List<Scope> parameterScopes = new ArrayList<>();
    private final List<Scope> sourceScopes = new ArrayList<>();
    /** Those that are objects; without a problem one for each source. */
    private final List<Item> sourceItems = new ArrayList<>();
    private final List<CellScope> cellScopes = new ArrayList<>();
    private final Set<String> parameterIds = new HashSet<>();
    private final Set<String> sourceIds = new HashSet<>();
    /** Without a readable ID somewhere, "not found" could be a consequence of that and is not reported. */
    private boolean allParameterIdsKnown = true;
    private boolean allSourceIdsKnown = true;
    private boolean allCellIdsKnown = true;

    private TemplateParser(JsonNode root) {
        this.root = root;
    }

    /**
     * @return with the cells in the order sent, to be normalized by {@link TemplateNormalizer}
     * @throws org.aibi.common.error.ApiException 422 {@code REPORT_INVALID} or {@code REPORT_TOO_LARGE}
     */
    public static ReportTemplate parse(JsonNode root) {
        if (root == null || !root.isObject()) {
            throw ReportInvalidDetails.exception(List.of(ReportProblem.ofTemplate("",
                    ReportInvalidReason.INVALID_STRUCTURE, "报表模板必须是一个对象")));
        }
        requireVersionAndSize(root);
        return new TemplateParser(root).read();
    }

    /** {@code C4} for row 4, column 3, as everywhere in the user interface. */
    public static String cellName(int row, int column) {
        StringBuilder letters = new StringBuilder();
        for (int rest = column; rest > 0; rest = (rest - 1) / 26) {
            letters.insert(0, (char) ('A' + (rest - 1) % 26));
        }
        return letters.toString() + row;
    }

    // ---- step 1 ------------------------------------------------------------------------------------

    /** A missing version is a missing field (step 2). So is a size that is no number. */
    private static void requireVersionAndSize(JsonNode root) {
        if (root.has("templateVersion")) {
            Long version = integer(root.get("templateVersion"));
            if (version == null || version != ReportTemplate.VERSION) {
                throw ReportInvalidDetails.exception(List.of(ReportProblem.ofTemplate("templateVersion",
                        ReportInvalidReason.TEMPLATE_VERSION_UNSUPPORTED,
                        "不支持的模板版本，应为 " + ReportTemplate.VERSION)));
            }
        }
        Long rows = integer(root.get("rowCount"));
        if (rows != null && rows > MAX_ROWS) {
            throw ReportTooLargeDetails.exception(Limit.TEMPLATE_ROWS, MAX_ROWS, "报表模板最多 " + MAX_ROWS + " 行");
        }
        Long columns = integer(root.get("columnCount"));
        if (columns != null && columns > MAX_COLUMNS) {
            throw ReportTooLargeDetails.exception(Limit.TEMPLATE_COLUMNS, MAX_COLUMNS,
                    "报表模板最多 " + MAX_COLUMNS + " 列");
        }
        JsonNode cells = root.get("cells");
        if (cells != null && cells.isArray() && cells.size() > MAX_CELLS) {
            throw ReportTooLargeDetails.exception(Limit.TEMPLATE_CELLS, MAX_CELLS,
                    "报表模板最多 " + MAX_CELLS + " 个格子");
        }
    }

    // ---- step 2 ------------------------------------------------------------------------------------

    private ReportTemplate read() {
        Item item = new Item(template, root, "");
        item.refuseUnknownFields("templateVersion", "rowCount", "columnCount", "parameters", "columnWidths", "sources",
                "cells", "page");
        if (!root.has("templateVersion")) {
            item.invalid("templateVersion", "缺少 templateVersion");
        }
        Integer rowCount = item.positiveInt("rowCount");
        Integer columnCount = item.positiveInt("columnCount");
        Page page = readPage(item, rowCount);
        List<ColumnWidth> widths = readColumnWidths(columnCount);
        List<Parameter> parameters = readParameters(item);
        List<ReportTemplate.Source> sourcesWithoutLinks = readSources(item);
        List<ReportTemplate.Cell> cells = readCells(item, rowCount, columnCount);
        // Whether a link is right depends on the cell it is to.
        List<List<SourceLink>> links = readLinks();

        List<ReportProblem> problems = new ArrayList<>(template.problems);
        problems.addAll(columnWidths.problems);
        parameterScopes.forEach(scope -> problems.addAll(scope.problems));
        sourceScopes.forEach(scope -> problems.addAll(scope.problems));
        cellScopes.stream()
                .sorted(CellScope.BY_POSITION)
                .forEach(scope -> problems.addAll(scope.problems));
        if (!problems.isEmpty()) {
            throw ReportInvalidDetails.exception(problems);
        }
        requireNotTooManyConditions(cells);
        List<ReportTemplate.Source> sources = new ArrayList<>(sourcesWithoutLinks.size());
        for (int i = 0; i < sourcesWithoutLinks.size(); i++) {
            ReportTemplate.Source source = sourcesWithoutLinks.get(i);
            sources.add(new ReportTemplate.Source(source.id(), source.name(), source.datasetId(), source.filters(),
                    links.get(i)));
        }
        return new ReportTemplate(ReportTemplate.VERSION, rowCount, columnCount, parameters, widths, sources, cells, page);
    }

    private static Page readPage(Item template, Integer rowCount) {
        Item page = template.optionalObject("page");
        if (page == null) {
            return null;
        }
        page.refuseUnknownFields("paper", "orientation", "margins", "headerRows");
        return new Page(page.enumValue("paper", ReportTemplate.Paper.class, false),
                page.enumValue("orientation", ReportTemplate.Orientation.class, false),
                readMargins(page.optionalObject("margins")), readHeaderRows(page.optionalObject("headerRows"), rowCount));
    }

    private static Margins readMargins(Item item) {
        if (item == null) {
            return null;
        }
        item.refuseUnknownFields("top", "right", "bottom", "left");
        Integer top = item.intBetween("top", 5, 50, true);
        Integer right = item.intBetween("right", 5, 50, true);
        Integer bottom = item.intBetween("bottom", 10, 50, true);
        Integer left = item.intBetween("left", 5, 50, true);
        return top == null || right == null || bottom == null || left == null ? null
                : new Margins(top, right, bottom, left);
    }

    private static HeaderRows readHeaderRows(Item item, Integer rowCount) {
        if (item == null) {
            return null;
        }
        item.refuseUnknownFields("mode", "from", "to");
        HeaderRows.Mode mode = item.enumValue("mode", HeaderRows.Mode.class, true);
        if (mode != HeaderRows.Mode.ROWS) {
            if (item.node.has("from") || item.node.has("to")) {
                item.invalid(item.node.has("from") ? "from" : "to", "只有指定表头行时才能填写起止行");
            }
            return mode == null ? null : new HeaderRows(mode, null, null);
        }
        Integer from = item.intBetween("from", 1, MAX_ROWS, true);
        Integer to = item.intBetween("to", 1, MAX_ROWS, true);
        if (to == null) {
            return null;
        }
        if (from != null && (to < from || to - from >= HeaderRows.MAX_ROWS)) {
            item.invalid("to", "表头必须是连续的 1 至 " + HeaderRows.MAX_ROWS + " 行");
        }
        if (rowCount != null && to > rowCount) {
            item.scope.add(item.at("to"), ReportInvalidReason.OUT_OF_GRID, "表头结束行超出了模板范围");
        }
        return from == null ? null : new HeaderRows(mode, from, to);
    }

    private List<ColumnWidth> readColumnWidths(Integer columnCount) {
        Item parent = new Item(columnWidths, root, "");
        JsonNode array = parent.array("columnWidths", false);
        if (array == null) {
            return List.of();
        }
        if (array.size() > MAX_COLUMNS) {
            parent.invalid("columnWidths", "最多设置 " + MAX_COLUMNS + " 列");
        }
        List<ColumnWidth> widths = new ArrayList<>();
        Set<Integer> columns = new HashSet<>();
        for (Item item : parent.items("columnWidths")) {
            item.refuseUnknownFields("column", "width");
            Integer column = item.intBetween("column", 1, MAX_COLUMNS, true);
            Integer width = item.intBetween("width", ColumnWidth.MIN_WIDTH, ColumnWidth.MAX_WIDTH, true);
            if (column != null && !columns.add(column)) {
                columnWidths.add(item.at("column"), ReportInvalidReason.DUPLICATE,
                        "第 " + column + " 列的列宽设置了两次，请删掉一个");
            }
            if (column != null && columnCount != null && column > columnCount) {
                columnWidths.add(item.at("column"), ReportInvalidReason.OUT_OF_GRID,
                        "列宽设置在第 " + column + " 列，超出了模板的 " + columnCount + " 列");
            }
            if (column != null && width != null) {
                widths.add(new ColumnWidth(column, width));
            }
        }
        return widths;
    }

    private enum DefaultMode { FIXED, RELATIVE }

    private List<Parameter> readParameters(Item parent) {
        if (!parent.node.has("parameters")) {
            return List.of();
        }
        JsonNode array = parent.array("parameters", false);
        if (array == null) {
            allParameterIdsKnown = false;
            return List.of();
        }
        if (array.size() > MAX_PARAMETERS) {
            parent.invalid("parameters", "报表参数最多 " + MAX_PARAMETERS + " 个");
        }
        List<Parameter> parameters = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (int i = 0; i < array.size(); i++) {
            JsonNode node = array.get(i);
            String id = itemId(node.get("id"));
            Scope scope = new Scope("第 " + (i + 1) + " 个参数", null, null, ReportInvalidDetails.MAX_PROBLEMS);
            parameterScopes.add(scope);
            allParameterIdsKnown &= id != null;
            Item item = Item.of(scope, node, "parameters[" + i + "]");
            if (item == null) {
                continue;
            }
            item.refuseUnknownFields("id", "name", "type", "valueType", "required", "optionSource", "defaultValue");
            item.itemId("id");
            if (id != null && !parameterIds.add(id)) {
                scope.add(item.at("id"), ReportInvalidReason.DUPLICATE, "两个参数的 ID 相同：" + id);
            }
            String name = item.string("name");
            if (name != null) {
                String stripped = name.strip();
                if (name.indexOf('\u0000') >= 0) {
                    item.invalid("name", "名称包含不允许的字符");
                } else if (stripped.isEmpty() || length(stripped) > MAX_NAME_LENGTH) {
                    item.invalid("name", "名称去掉首尾空白后须为 1～" + MAX_NAME_LENGTH + " 个字符");
                } else if (!names.add(stripped)) {
                    scope.add(item.at("name"), ReportInvalidReason.DUPLICATE, "两个参数的名称相同：" + stripped);
                }
            }
            ParameterType type = item.enumValue("type", ParameterType.class, true);
            Boolean required = item.optionalBoolean("required");
            boolean temporal = type == ParameterType.DATE_RANGE || type == ParameterType.MONTH;
            ParameterValueType valueType = null;
            if (temporal && item.node.has("valueType")) {
                item.invalid("valueType", "日期范围和月份参数不能设置 valueType");
            } else {
                valueType = item.enumValue("valueType", ParameterValueType.class, false);
            }
            OptionSource optionSource = null;
            if (temporal && item.node.has("optionSource")) {
                item.invalid("optionSource", "日期范围和月份参数不能设置候选值来源");
            } else if (item.node.has("optionSource")) {
                optionSource = readOptionSource(item);
            }
            ParameterDefault defaultValue = item.node.has("defaultValue") ? readParameterDefault(item) : null;
            if (scope.problems.isEmpty()) {
                parameters.add(new Parameter(id, name, type, valueType, Boolean.TRUE.equals(required), optionSource,
                        defaultValue));
            }
        }
        return parameters;
    }

    private static OptionSource readOptionSource(Item param) {
        Item item = Item.of(param.scope, param.node.get("optionSource"), param.at("optionSource"));
        if (item == null) {
            return null;
        }
        item.refuseUnknownFields("datasetId", "fieldId");
        Long datasetId = item.resourceId("datasetId");
        Long fieldId = item.resourceId("fieldId");
        return datasetId != null && fieldId != null ? new OptionSource(datasetId, fieldId) : null;
    }

    private static ParameterDefault readParameterDefault(Item param) {
        Item item = Item.of(param.scope, param.node.get("defaultValue"), param.at("defaultValue"));
        if (item == null) {
            return null;
        }
        DefaultMode mode = item.enumValue("mode", DefaultMode.class, true);
        if (mode == null) {
            return null;
        }
        if (mode == DefaultMode.RELATIVE) {
            item.refuseUnknownFields("mode", "preset");
            RelativePreset preset = item.enumValue("preset", RelativePreset.class, true);
            return preset == null ? null : new RelativeDefault(preset);
        }
        item.refuseUnknownFields("mode", "value");
        JsonNode valueNode = item.node.get("value");
        if (valueNode == null || valueNode.isNull()) {
            item.invalid("value", valueNode == null ? "缺少 value" : "固定默认值不能为空");
            return null;
        }
        if (valueNode.isArray()) {
            List<Object> list = new ArrayList<>(valueNode.size());
            boolean ok = true;
            for (int i = 0; i < valueNode.size(); i++) {
                JsonNode elem = valueNode.get(i);
                if (elem.isNull()) {
                    list.add(null);
                } else {
                    Object scalar = scalar(elem);
                    if (scalar == null) {
                        item.invalid("value[" + i + "]", "默认值元素必须是文字、数字、布尔值或空");
                        ok = false;
                    } else {
                        list.add(scalar);
                    }
                }
            }
            return ok ? new FixedDefault(list) : null;
        }
        Object scalar = scalar(valueNode);
        if (scalar == null) {
            item.invalid("value", "固定默认值必须是文字、数字、布尔值或数组");
            return null;
        }
        return new FixedDefault(scalar);
    }

    /** Without their {@code links}, see {@link #readLinks}. */
    private List<ReportTemplate.Source> readSources(Item parent) {
        JsonNode array = parent.array("sources", true);
        if (array == null) {
            allSourceIdsKnown = false;
            return List.of();
        }
        if (array.size() > MAX_SOURCES) {
            parent.invalid("sources", "数据来源最多 " + MAX_SOURCES + " 个");
        }
        List<ReportTemplate.Source> sources = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (int i = 0; i < array.size(); i++) {
            JsonNode node = array.get(i);
            String id = itemId(node.get("id"));
            Scope scope = new Scope("第 " + (i + 1) + " 个来源", null, id, ReportInvalidDetails.MAX_PROBLEMS);
            sourceScopes.add(scope);
            allSourceIdsKnown &= id != null;
            Item item = Item.of(scope, node, "sources[" + i + "]");
            if (item == null) {
                continue;
            }
            sourceItems.add(item);
            item.refuseUnknownFields("id", "name", "datasetId", "filters", "links");
            item.itemId("id");
            if (id != null && !sourceIds.add(id)) {
                scope.add(item.at("id"), ReportInvalidReason.DUPLICATE, "两个来源的 ID 相同：" + id);
            }
            String name = item.string("name");
            if (name != null) {
                String stripped = name.strip();
                if (name.indexOf('\u0000') >= 0) {
                    item.invalid("name", "名称包含不允许的字符");
                } else if (stripped.isEmpty() || length(stripped) > MAX_NAME_LENGTH) {
                    item.invalid("name", "名称去掉首尾空白后须为 1～" + MAX_NAME_LENGTH + " 个字符");
                } else if (!names.add(stripped)) {
                    scope.add(item.at("name"), ReportInvalidReason.DUPLICATE, "两个来源的名称相同：" + stripped);
                }
            }
            Long datasetId = item.resourceId("datasetId");
            List<ReportTemplate.Filter> filters = readFilters(item);
            if (scope.problems.isEmpty()) {
                sources.add(new ReportTemplate.Source(id, name, datasetId, filters));
            }
        }
        return sources;
    }

    /** After the cells have been read. For each of {@link #sourceItems}. */
    private List<List<SourceLink>> readLinks() {
        Map<String, CellScope> cells = new HashMap<>(cellScopes.size() * 2);
        Set<String> ambiguous = new HashSet<>();
        for (CellScope scope : cellScopes) {
            if (scope.cellId != null && cells.put(scope.cellId, scope) != null) {
                ambiguous.add(scope.cellId);
            }
        }
        List<List<SourceLink>> links = new ArrayList<>(sourceItems.size());
        for (Item source : sourceItems) {
            links.add(readLinks(source, cells, ambiguous));
        }
        return links;
    }

    /** @param ambiguous IDs of several cells, a problem already: which one is meant is not known */
    private List<SourceLink> readLinks(Item source, Map<String, CellScope> cells, Set<String> ambiguous) {
        Scope scope = source.scope;
        List<Item> items = source.items("links");
        if (items.size() > MAX_LINKS) {
            source.invalid("links", "来源关联最多 " + MAX_LINKS + " 条");
        }
        List<SourceLink> links = new ArrayList<>(items.size());
        Set<String> linked = new HashSet<>();
        for (Item item : items) {
            item.refuseUnknownFields("fieldId", "cellId");
            Long fieldId = item.resourceId("fieldId");
            String cellId = item.itemId("cellId");
            if (cellId == null) {
                continue;
            }
            CellScope target = cells.get(cellId);
            if (!linked.add(cellId)) {
                scope.add(item.at("cellId"), ReportInvalidReason.DUPLICATE, scope.label + " 有两条到"
                        + (target == null ? "同一个格子" : " " + target.label + " ") + "的关联，请删掉一条");
            } else if (target == null) {
                if (allCellIdsKnown) {
                    scope.add(item.at("cellId"), ReportInvalidReason.LINK_INVALID,
                            scope.label + " 关联的分组格不存在，请重新选择或删掉这条关联");
                }
            } else if (target.content != null && !ambiguous.contains(cellId)) {
                boolean group = target.content instanceof ReportTemplate.Group;
                if (!group || ((ReportTemplate.Group) target.content).sourceId().equals(scope.sourceId)) {
                    scope.add(item.at("cellId"), ReportInvalidReason.LINK_INVALID, scope.label + " 关联的 " + target.label
                            + (group ? " 是它自己的格子，只能关联别的来源的分组格" : " 不是分组格，只能关联别的来源的分组格"),
                            cellId);
                }
            }
            if (fieldId != null) {
                links.add(new SourceLink(fieldId, cellId));
            }
        }
        return links;
    }

    private List<ReportTemplate.Filter> readFilters(Item source) {
        List<ReportTemplate.Filter> filters = new ArrayList<>();
        for (Item item : source.items("filters")) {
            item.refuseUnknownFields("fieldId", "operator", "values", "parameterId", "dateOffset");
            Long fieldId = item.resourceId("fieldId");
            FilterOperator operator = item.enumValue("operator", FilterOperator.class, true);
            List<Object> values = new ArrayList<>();
            JsonNode array = item.array("values", false);
            for (int i = 0; array != null && i < array.size(); i++) {
                Object value = scalar(array.get(i));
                if (value == null) {
                    item.invalid("values[" + i + "]", "筛选值必须是文字、数字或布尔值");
                } else {
                    values.add(value);
                }
            }
            String parameterId = item.node.has("parameterId") ? item.itemId("parameterId") : null;
            DateOffset dateOffset = item.node.has("dateOffset") ? readDateOffset(item) : null;
            if (parameterId != null && !values.isEmpty()) {
                item.invalid("values", "筛选条件不能同时设置 parameterId 和 values");
            }
            if (parameterId != null && allParameterIdsKnown && !parameterIds.contains(parameterId)) {
                source.scope.add(item.at("parameterId"), ReportInvalidReason.PARAMETER_NOT_FOUND,
                        source.scope.label + " 引用的参数不存在，请重新选择");
            }
            if (fieldId != null && operator != null) {
                filters.add(new ReportTemplate.Filter(fieldId, operator, values, parameterId, dateOffset));
            }
        }
        return filters;
    }

    private static DateOffset readDateOffset(Item filter) {
        Item item = Item.of(filter.scope, filter.node.get("dateOffset"), filter.at("dateOffset"));
        if (item == null) {
            return null;
        }
        item.refuseUnknownFields("unit", "amount");
        DateOffsetUnit unit = item.enumValue("unit", DateOffsetUnit.class, true);
        Long amount = integer(item.node.get("amount"));
        if (amount == null || amount < DateOffset.MIN_AMOUNT || amount > DateOffset.MAX_AMOUNT) {
            item.invalid("amount", item.node.has("amount")
                    ? "偏移量必须是 " + DateOffset.MIN_AMOUNT + "～" + DateOffset.MAX_AMOUNT + " 的整数"
                    : "缺少 amount");
            return null;
        }
        return unit == null ? null : new DateOffset(unit, amount.intValue());
    }

    private List<ReportTemplate.Cell> readCells(Item parent, Integer rowCount, Integer columnCount) {
        JsonNode array = parent.array("cells", true);
        if (array == null) {
            return List.of();
        }
        List<ReportTemplate.Cell> cells = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        List<CellScope> placed = new ArrayList<>();
        for (int i = 0; i < array.size(); i++) {
            JsonNode node = array.get(i);
            CellScope scope = CellScope.of(node, i);
            cellScopes.add(scope);
            allCellIdsKnown &= scope.cellId != null;
            Item item = Item.of(scope, node, "cells[" + i + "]");
            if (item == null) {
                continue;
            }
            item.refuseUnknownFields("id", "row", "column", "rowSpan", "columnSpan", "expand", "leftParent", "upParent",
                    "style", "conditions", "content");
            item.itemId("id");
            Integer row = item.positiveInt("row");
            Integer column = item.positiveInt("column");
            Integer rowSpan = item.intBetween("rowSpan", 1, MAX_ROWS, false);
            Integer columnSpan = item.intBetween("columnSpan", 1, MAX_COLUMNS, false);
            ReportTemplate.Expand expand = item.enumValue("expand", ReportTemplate.Expand.class, false);
            Parent leftParent = readParent(item, Axis.ROWS);
            Parent upParent = readParent(item, Axis.COLUMNS);
            CellStyle style = readStyle(item);
            List<Condition> conditions = readConditions(item);
            ReportTemplate.Content content = readContent(item);
            scope.content = content;

            if (scope.cellId != null && !ids.add(scope.cellId)) {
                scope.add(item.at("id"), ReportInvalidReason.DUPLICATE, scope.label + " 和另一个格子的 ID 相同");
            }
            if (row != null && column != null) {
                scope.lastRow = (long) row + (rowSpan == null ? 1 : rowSpan) - 1;
                scope.lastColumn = (long) column + (columnSpan == null ? 1 : columnSpan) - 1;
                CellScope other = firstOverlapping(scope, placed);
                placed.add(scope);
                if (other != null) {
                    boolean samePlace = other.row == scope.row && other.column == scope.column;
                    scope.add(item.at(""), ReportInvalidReason.DUPLICATE, samePlace
                            ? scope.label + " 有两个格子，请删掉一个"
                            : scope.label + " 和 " + other.label + " 占的位置重叠，请移开或取消合并", other.cellId);
                }
                if (rowCount != null && columnCount != null
                        && (scope.lastRow > rowCount || scope.lastColumn > columnCount)) {
                    scope.add(item.at(""), ReportInvalidReason.OUT_OF_GRID, scope.label + " 超出了模板的 " + rowCount
                            + " 行 " + columnCount + " 列");
                }
            }
            if (content instanceof ReportTemplate.Bound bound && allSourceIdsKnown
                    && !sourceIds.contains(bound.sourceId())) {
                scope.add(item.at("content.sourceId"), ReportInvalidReason.SOURCE_NOT_FOUND,
                        scope.label + " 用的数据来源不存在，请重新选择");
            }
            if (scope.problems.isEmpty()) {
                cells.add(new ReportTemplate.Cell(scope.cellId, row, column, rowSpan, columnSpan, expand, leftParent,
                        upParent, style, conditions, content));
            }
            if (scope.problems.isEmpty() && content instanceof ReportTemplate.Formula formula) {
                scope.expression = formula.expression();
            }
            scope.leftParentId = leftParent == null ? null : leftParent.cellId();
            scope.upParentId = upParent == null ? null : upParent.cellId();
        }
        // The parent, or a cell a formula refers to, may come later in the list.
        for (int i = 0; allCellIdsKnown && i < cellScopes.size(); i++) {
            CellScope scope = cellScopes.get(i);
            for (Axis axis : Axis.values()) {
                String parentId = axis == Axis.ROWS ? scope.leftParentId : scope.upParentId;
                if (parentId != null && !ids.contains(parentId)) {
                    scope.add("cells[" + i + "]." + axis.parentKey() + ".cellId", ReportInvalidReason.PARENT_NOT_FOUND,
                            scope.label + " 的" + axis.parentLabel() + "不存在，请重新选择");
                }
            }
        }
        checkFormulas();
        return cells;
    }

    /** The syntax of each formula, then the cells it refers to. */
    private void checkFormulas() {
        Map<String, String> names = new HashMap<>(cellScopes.size() * 2);
        for (CellScope scope : cellScopes) {
            if (scope.cellId != null) {
                names.put(scope.cellId, scope.label);
            }
        }
        for (int i = 0; i < cellScopes.size(); i++) {
            CellScope scope = cellScopes.get(i);
            if (scope.expression == null) {
                continue;
            }
            String path = "cells[" + i + "].content.expression";
            try {
                Integer missingAt = FormulaParser.parse(scope.expression, names::get).missingReferenceAt();
                if (missingAt != null && allCellIdsKnown) {
                    scope.add(path, ReportInvalidReason.REFERENCE_NOT_FOUND, scope.label + " 的公式第 " + missingAt
                            + " 个字符处引用的格子不存在，可能已经删掉了，请重新选择");
                }
            } catch (FormulaSyntaxException e) {
                scope.add(path, ReportInvalidReason.FORMULA_SYNTAX, scope.label + " 的" + e.getMessage());
            }
        }
    }

    /** The first by row and column of the cells read before that cover a place this one covers too, or {@code null}. */
    private static CellScope firstOverlapping(CellScope cell, List<CellScope> before) {
        CellScope first = null;
        for (CellScope other : before) {
            if (other.row <= cell.lastRow && cell.row <= other.lastRow && other.column <= cell.lastColumn
                    && cell.column <= other.lastColumn && (first == null || CellScope.BY_POSITION.compare(other, first) < 0)) {
                first = other;
            }
        }
        return first;
    }

    private static CellStyle readStyle(Item cell) {
        if (!cell.node.has("style")) {
            return null;
        }
        Item item = Item.of(cell.scope, cell.node.get("style"), cell.at("style"));
        if (item == null) {
            return null;
        }
        item.refuseUnknownFields("numberFormat", "align", "bold", "italic", "fontSize", "color", "backgroundColor",
                "borders");
        TextAlign align = item.enumValue("align", TextAlign.class, false);
        return new CellStyle(readNumberFormat(item), align, item.optionalBoolean("bold"), item.optionalBoolean("italic"),
                item.intBetween("fontSize", 6, 72, false), color(item, "color"), color(item, "backgroundColor"),
                readBorders(item.optionalObject("borders")));
    }

    private static List<Condition> readConditions(Item cell) {
        JsonNode array = cell.array("conditions", false);
        if (array != null && array.size() > Condition.MAX_PER_CELL) {
            cell.scope.add(cell.at("conditions"), ReportInvalidReason.TOO_MANY_CONDITIONS, cell.scope.label + " 有 "
                    + array.size() + " 条条件，一个格子最多 " + Condition.MAX_PER_CELL + " 条，请删掉一些");
            return List.of();
        }
        List<Condition> conditions = new ArrayList<>();
        for (int i = 0; array != null && i < array.size(); i++) {
            Item item = Item.of(cell.scope, array.get(i), cell.at("conditions[" + i + "]"));
            Condition condition = item == null ? null : readCondition(item, "第 " + (i + 1) + " 条条件");
            if (condition != null) {
                conditions.add(condition);
            }
        }
        return conditions;
    }

    /** {@code null} after a problem. Any number of values is read, step 10 counts them. */
    private static Condition readCondition(Item item, String label) {
        item.refuseUnknownFields("operator", "values", "style");
        ConditionOperator operator = item.enumValue("operator", ConditionOperator.class, true);
        JsonNode array = item.array("values", false);
        List<Object> values = new ArrayList<>();
        for (int i = 0; array != null && i < array.size(); i++) {
            Object value = readConditionValue(item, "values[" + i + "]", array.get(i), label);
            if (value != null) {
                values.add(value);
            }
        }
        Item style = Item.of(item.scope, item.node.get("style"), item.at("style"));
        if (style == null) {
            return null;
        }
        style.refuseUnknownFields("color", "backgroundColor", "bold");
        ConditionStyle effect = new ConditionStyle(color(style, "color"), color(style, "backgroundColor"),
                style.optionalBoolean("bold"));
        if (Boolean.FALSE.equals(effect.bold())) {
            style.invalid("bold", label + "的 bold 只能是 true，条件不能取消加粗");
        }
        if (style.node.isEmpty()) {
            style.invalid("", label + "没有效果，字色、底色、加粗至少设置一项");
        }
        return operator == null ? null : new Condition(operator, values, effect);
    }

    /** A {@code BigDecimal} or a {@code String}, {@code null} after a problem. */
    private static Object readConditionValue(Item condition, String key, JsonNode node, String label) {
        if (node.isString()) {
            String text = node.asString();
            if (text.indexOf('\u0000') >= 0) {
                condition.invalid(key, label + "的值包含不允许的字符");
                return null;
            }
            if (length(text) > MAX_TEXT_LENGTH) {
                condition.invalid(key, label + "的值最多 " + MAX_TEXT_LENGTH + " 个字符");
                return null;
            }
            return text;
        }
        if (!JsonNumbers.fitsJsonb(node)) {
            condition.invalid(key, label + (node.isNumber() ? "的值太大" : "的值必须是数字或文字"));
            return null;
        }
        return node.decimalValue();
    }

    /** @param cells all of the template, in the order sent */
    private static void requireNotTooManyConditions(List<ReportTemplate.Cell> cells) {
        int count = 0;
        for (int i : IntStream.range(0, cells.size()).boxed()
                .sorted(Comparator.comparingInt((Integer i) -> cells.get(i).row())
                        .thenComparingInt(i -> cells.get(i).column())).toList()) {
            count += cells.get(i).conditions().size();
            if (count > Condition.MAX_PER_TEMPLATE) {
                throw ReportInvalidDetails.exception(List.of(new ReportProblem("cells[" + i + "].conditions",
                        cells.get(i).id(), null, null, ReportInvalidReason.TOO_MANY_CONDITIONS,
                        "整份报表最多 " + Condition.MAX_PER_TEMPLATE + " 条条件，到 "
                                + cellName(cells.get(i).row(), cells.get(i).column()) + " 已经超过，请删掉一些")));
            }
        }
    }

    private static String color(Item item, String key) {
        String value = item.node.has(key) ? item.string(key) : null;
        if (value != null && !COLOR.matcher(value).matches()) {
            item.invalid(key, "颜色必须是 #RRGGBB 格式");
        }
        return value;
    }

    private static ReportTemplate.Borders readBorders(Item item) {
        if (item == null) {
            return null;
        }
        item.refuseUnknownFields("top", "right", "bottom", "left");
        return new ReportTemplate.Borders(readBorder(item.optionalObject("top")), readBorder(item.optionalObject("right")),
                readBorder(item.optionalObject("bottom")), readBorder(item.optionalObject("left")));
    }

    private static ReportTemplate.Border readBorder(Item item) {
        if (item == null) {
            return null;
        }
        item.refuseUnknownFields("style", "color");
        ReportTemplate.BorderStyle style = item.enumValue("style", ReportTemplate.BorderStyle.class, true);
        return style == null ? null : new ReportTemplate.Border(style, color(item, "color"));
    }

    private static NumberFormat readNumberFormat(Item style) {
        if (!style.node.has("numberFormat")) {
            return null;
        }
        Item item = Item.of(style.scope, style.node.get("numberFormat"), style.at("numberFormat"));
        if (item == null) {
            return null;
        }
        item.refuseUnknownFields("type", "decimals", "grouping");
        NumberFormatType type = item.enumValue("type", NumberFormatType.class, true);
        Integer decimals = item.intBetween("decimals", 0, NumberFormat.MAX_DECIMALS, false);
        Boolean grouping = item.optionalBoolean("grouping");
        if (type == null) {
            return null;
        }
        if ((type == NumberFormatType.AUTO || type == NumberFormatType.INTEGER) && item.node.has("decimals")) {
            item.invalid("decimals", "只有小数和百分比格式可以设置小数位数");
        }
        return new NumberFormat(type, decimals, grouping);
    }

    private static Parent readParent(Item cell, Axis axis) {
        String key = axis.parentKey();
        if (!cell.node.has(key)) {
            return null;
        }
        Item item = Item.of(cell.scope, cell.node.get(key), cell.at(key));
        if (item == null) {
            return null;
        }
        item.refuseUnknownFields("mode", "cellId");
        Parent.Mode mode = item.enumValue("mode", Parent.Mode.class, true);
        if (mode == null) {
            return null;
        }
        if (mode == Parent.Mode.CELL) {
            String cellId = item.itemId("cellId");
            return cellId == null ? null : new Parent(mode, cellId);
        }
        if (item.node.has("cellId")) {
            item.invalid("cellId", "cellId 只能和 CELL 一起写");
            return null;
        }
        return new Parent(mode, null);
    }

    private enum ContentType { TEXT, GROUP, DETAIL, VALUE, AGGREGATE, FORMULA }

    private enum TextPartType { LITERAL, PARAMETER }

    /** {@code null} after a problem. */
    private ReportTemplate.Content readContent(Item cell) {
        Item item = Item.of(cell.scope, cell.node.get("content"), cell.at("content"));
        ContentType type = item == null ? null : item.enumValue("type", ContentType.class, true);
        if (type == null) {
            return null;
        }
        if (type == ContentType.TEXT) {
            item.refuseUnknownFields("type", "text", "parts");
            String text = item.string("text");
            if (text != null && text.indexOf('\u0000') >= 0) {
                item.invalid("text", "文字包含不允许的字符");
            } else if (text != null && length(text) > MAX_TEXT_LENGTH) {
                item.invalid("text", "文字最多 " + MAX_TEXT_LENGTH + " 个字符");
            }
            List<TextPart> parts = readTextParts(item, text);
            return text == null ? null : new ReportTemplate.Text(text, parts);
        }
        if (type == ContentType.FORMULA) {
            item.refuseUnknownFields("type", "expression");
            String expression = item.string("expression");
            if (expression != null && expression.indexOf('\u0000') >= 0) {
                item.invalid("expression", "公式包含不允许的字符");
            } else if (expression != null && length(expression) > MAX_EXPRESSION_LENGTH) {
                item.invalid("expression", "公式太长");
            }
            return expression == null ? null : new ReportTemplate.Formula(expression);
        }
        item.refuseUnknownFields(switch (type) {
            case GROUP -> new String[] {"type", "sourceId", "fieldId", "timeGrain", "direction"};
            case DETAIL -> new String[] {"type", "sourceId", "fieldId", "sorts"};
            case AGGREGATE -> new String[] {"type", "sourceId", "fieldId", "aggregation"};
            default -> new String[] {"type", "sourceId", "fieldId"};
        });
        String sourceId = item.itemId("sourceId");
        Long fieldId = item.resourceId("fieldId");
        TimeGrain grain = type != ContentType.GROUP ? null : item.enumValue("timeGrain", TimeGrain.class, false);
        SortDirection direction = type != ContentType.GROUP ? null
                : item.enumValue("direction", SortDirection.class, false);
        Aggregation aggregation = type != ContentType.AGGREGATE ? null
                : item.enumValue("aggregation", Aggregation.class, true);
        List<ReportTemplate.Sort> sorts = type != ContentType.DETAIL ? List.of() : readSorts(item);
        if (sourceId == null || fieldId == null) {
            return null;
        }
        return switch (type) {
            case GROUP -> new ReportTemplate.Group(sourceId, fieldId, grain, direction);
            case DETAIL -> new ReportTemplate.Detail(sourceId, fieldId, sorts);
            case AGGREGATE -> new ReportTemplate.Aggregate(sourceId, fieldId, aggregation);
            default -> new ReportTemplate.Value(sourceId, fieldId);
        };
    }

    private List<TextPart> readTextParts(Item content, String text) {
        if (!content.node.has("parts")) {
            return List.of();
        }
        JsonNode array = content.array("parts", false);
        if (array == null) {
            return List.of();
        }
        if (array.size() > MAX_TEXT_PARTS) {
            content.invalid("parts", "文字格分段最多 " + MAX_TEXT_PARTS + " 项");
        }
        if (!array.isEmpty() && text != null && !text.isEmpty()) {
            content.invalid("text", "使用 parts 插入参数时，text 必须为空串");
        }
        List<TextPart> parts = new ArrayList<>(array.size());
        int literalLength = 0;
        for (int i = 0; i < array.size(); i++) {
            Item part = Item.of(content.scope, array.get(i), content.at("parts[" + i + "]"));
            if (part == null) {
                continue;
            }
            TextPartType partType = part.enumValue("type", TextPartType.class, true);
            if (partType == null) {
                continue;
            }
            if (partType == TextPartType.LITERAL) {
                part.refuseUnknownFields("type", "text");
                String literal = part.string("text");
                if (literal != null) {
                    if (literal.indexOf('\u0000') >= 0) {
                        part.invalid("text", "文字包含不允许的字符");
                    } else {
                        int cp = length(literal);
                        literalLength += cp;
                        if (cp > MAX_TEXT_LENGTH || literalLength > MAX_TEXT_LENGTH) {
                            part.invalid("text", "文字最多 " + MAX_TEXT_LENGTH + " 个字符");
                        } else {
                            parts.add(new LiteralPart(literal));
                        }
                    }
                }
            } else {
                part.refuseUnknownFields("type", "parameterId");
                String paramId = part.itemId("parameterId");
                if (paramId != null) {
                    if (allParameterIdsKnown && !parameterIds.contains(paramId)) {
                        content.scope.add(part.at("parameterId"), ReportInvalidReason.PARAMETER_NOT_FOUND,
                                content.scope.label + " 引用的参数不存在，请重新选择");
                    } else {
                        parts.add(new ParameterPart(paramId));
                    }
                }
            }
        }
        return parts;
    }

    private static List<ReportTemplate.Sort> readSorts(Item content) {
        List<Item> items = content.items("sorts");
        if (items.size() > MAX_SORTS) {
            content.invalid("sorts", "明细最多 " + MAX_SORTS + " 个排序键");
        }
        List<ReportTemplate.Sort> sorts = new ArrayList<>();
        Set<Long> fields = new HashSet<>();
        for (Item item : items) {
            item.refuseUnknownFields("fieldId", "direction");
            Long fieldId = item.resourceId("fieldId");
            SortDirection direction = item.enumValue("direction", SortDirection.class, true);
            if (fieldId != null && direction != null) {
                sorts.add(new ReportTemplate.Sort(fieldId, direction));
            }
            if (fieldId != null && !fields.add(fieldId)) {
                item.scope.add(item.at("fieldId"), ReportInvalidReason.DUPLICATE,
                        item.scope.label + " 的排序键里有重复的字段");
            }
        }
        return sorts;
    }

    // ---- problems and where they are ---------------------------------------------------------------

    /** What problems belong to: the template, a parameter, a source or a cell. */
    private static class Scope {

        final String label;
        final String cellId;
        final String sourceId;
        private final int limit;
        final List<ReportProblem> problems = new ArrayList<>();

        Scope(String label, String cellId, String sourceId, int limit) {
            this.label = label;
            this.cellId = cellId;
            this.sourceId = sourceId;
            this.limit = limit;
        }

        void add(String path, ReportInvalidReason reason, String message) {
            add(path, reason, message, null);
        }

        void add(String path, ReportInvalidReason reason, String message, String relatedCellId) {
            if (problems.size() < limit) {
                problems.add(new ReportProblem(path, cellId, relatedCellId, sourceId, reason, message));
            }
        }
    }

    /** Keeps the first problem only. Its row and column order it, last when they cannot be read. */
    private static final class CellScope extends Scope {

        static final Comparator<CellScope> BY_POSITION = Comparator.comparingInt((CellScope scope) -> scope.row)
                .thenComparingInt(scope -> scope.column);

        final int row;
        final int column;
        /** Inclusive; set once the place is known. */
        long lastRow;
        long lastColumn;
        /** The formula, when there was no problem on the way to it. */
        String expression;
        /** {@code null} when it could not be read. */
        ReportTemplate.Content content;
        String leftParentId;
        String upParentId;

        private CellScope(String label, String cellId, int row, int column) {
            super(label, cellId, null, 1);
            this.row = row;
            this.column = column;
        }

        static CellScope of(JsonNode node, int index) {
            Integer row = positiveInt(node.get("row"));
            Integer column = positiveInt(node.get("column"));
            boolean placed = row != null && column != null;
            return new CellScope(placed ? cellName(row, column) : "第 " + (index + 1) + " 个格子",
                    TemplateParser.itemId(node.get("id")), placed ? row : Integer.MAX_VALUE,
                    placed ? column : Integer.MAX_VALUE);
        }
    }

    /** An object of the template. Its readers return {@code null} after adding a problem. */
    private record Item(Scope scope, JsonNode node, String path) {

        /** {@code null}, with a problem, when it is no object. */
        static Item of(Scope scope, JsonNode node, String path) {
            if (node == null || !node.isObject()) {
                scope.add(path, ReportInvalidReason.INVALID_STRUCTURE, scope.label + " 的 " + lastKey(path)
                        + (node == null ? " 没有填" : " 必须是一个对象"));
                return null;
            }
            return new Item(scope, node, path);
        }

        String at(String key) {
            return key.isEmpty() ? path : path.isEmpty() ? key : path + "." + key;
        }

        void invalid(String key, String message) {
            scope.add(at(key), ReportInvalidReason.INVALID_STRUCTURE, scope.label + "：" + message);
        }

        void refuseUnknownFields(String... known) {
            Collection<String> names = Arrays.asList(known);
            for (String name : node.propertyNames()) {
                if (!names.contains(name)) {
                    boolean plain = PLAIN_KEY.matcher(name).matches();
                    invalid(plain ? name : "", plain ? "不支持 " + name + " 这项设置" : "有不支持的设置");
                }
            }
        }

        String string(String key) {
            JsonNode value = node.get(key);
            if (value == null || !value.isString()) {
                invalid(key, value == null ? "缺少 " + key : key + " 必须是文字");
                return null;
            }
            return value.asString();
        }

        Item optionalObject(String key) {
            return node.has(key) ? of(scope, node.get(key), at(key)) : null;
        }

        Boolean optionalBoolean(String key) {
            JsonNode value = node.get(key);
            if (value == null) {
                return null;
            }
            if (!value.isBoolean()) {
                invalid(key, key + " 必须是布尔值");
                return null;
            }
            return value.booleanValue();
        }

        String itemId(String key) {
            String id = TemplateParser.itemId(node.get(key));
            if (id == null) {
                invalid(key, node.has(key) ? key + " 只能是 1～64 个字母、数字、下划线或连字符" : "缺少 " + key);
            }
            return id;
        }

        Long resourceId(String key) {
            Long id = integer(node.get(key));
            if (id == null || id < 1) {
                invalid(key, node.has(key) ? key + " 必须是正整数" : "缺少 " + key);
                return null;
            }
            return id;
        }

        Integer positiveInt(String key) {
            Integer value = TemplateParser.positiveInt(node.get(key));
            if (value == null) {
                invalid(key, node.has(key) ? key + " 必须是正整数" : "缺少 " + key);
            }
            return value;
        }

        /** {@code null} also when it is left out and not required. */
        Integer intBetween(String key, int min, int max, boolean required) {
            if (!node.has(key)) {
                if (required) {
                    invalid(key, "缺少 " + key);
                }
                return null;
            }
            Long value = integer(node.get(key));
            if (value == null || value < min || value > max) {
                invalid(key, key + " 必须是 " + min + "～" + max + " 的整数");
                return null;
            }
            return value.intValue();
        }

        <E extends Enum<E>> E enumValue(String key, Class<E> type, boolean required) {
            JsonNode value = node.get(key);
            if (value == null) {
                if (required) {
                    invalid(key, "缺少 " + key);
                }
                return null;
            }
            for (E constant : type.getEnumConstants()) {
                if (value.isString() && constant.name().equals(value.asString())) {
                    return constant;
                }
            }
            invalid(key, key + " 的取值不对，可以是 " + String.join("、",
                    Arrays.stream(type.getEnumConstants()).map(Enum::name).toList()));
            return null;
        }

        /** {@code null} also when it is left out and not required. */
        JsonNode array(String key, boolean required) {
            JsonNode value = node.get(key);
            if (value != null && value.isArray()) {
                return value;
            }
            if (value != null || required) {
                invalid(key, value == null ? "缺少 " + key : key + " 必须是数组");
            }
            return null;
        }

        /** The objects of an optional array, without the elements that are none. */
        List<Item> items(String key) {
            JsonNode array = array(key, false);
            List<Item> items = new ArrayList<>();
            for (int i = 0; array != null && i < array.size(); i++) {
                Item item = Item.of(scope, array.get(i), at(key + "[" + i + "]"));
                if (item != null) {
                    items.add(item);
                }
            }
            return items;
        }

        private static String lastKey(String path) {
            return path.substring(path.lastIndexOf('.') + 1);
        }
    }

    // ---- values ------------------------------------------------------------------------------------

    private static int length(String text) {
        return text.codePointCount(0, text.length());
    }

    private static String itemId(JsonNode node) {
        return node != null && node.isString() && ITEM_ID.matcher(node.asString()).matches() ? node.asString() : null;
    }

    /** A whole number, also written like {@code 1.0}; {@code null} for anything else. */
    private static Long integer(JsonNode node) {
        if (!JsonNumbers.fitsJsonb(node)) {
            return null;
        }
        try {
            return node.decimalValue().longValueExact();
        } catch (ArithmeticException e) {
            return null;
        }
    }

    private static Integer positiveInt(JsonNode node) {
        Long value = integer(node);
        return value == null || value < 1 ? null : (int) Math.min(value, Integer.MAX_VALUE);
    }

    private static Object scalar(JsonNode node) {
        if (node.isString()) {
            return node.asString();
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (!JsonNumbers.fitsJsonb(node)) {
            return null;
        }
        return node.isIntegralNumber() && node.canConvertToLong() ? (Object) node.longValue() : node.decimalValue();
    }
}
