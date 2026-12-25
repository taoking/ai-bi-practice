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

import org.aibi.common.type.JsonNumbers;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.SortDirection;
import org.aibi.report.template.ReportTemplate.Parent;
import org.aibi.report.template.ReportTooLargeDetails.Limit;

import tools.jackson.databind.JsonNode;

/**
 * Reads a template from JSON: steps 1 and 2 of the checks (openapi {@code ReportTemplate}, 架构 §2.15.1). A step reports
 * all of its problems, one per cell; the next step runs only when there are none.
 *
 * <ul>
 *   <li>Unknown fields, enum values and content types are refused, not ignored: ignoring them would lose the merged cells
 *       or links of a later version and show wrong numbers. {@code null} is not the same as leaving a field out.</li>
 *   <li>Left to step 4, as openapi names {@code VALUE_COUNT} and {@code VALUE_TYPE_MISMATCH} for them: how many filters
 *       and filter values there are, and what the values look like.</li>
 * </ul>
 */
public final class TemplateParser {

    static final int MAX_ROWS = 200;
    static final int MAX_COLUMNS = 50;
    static final int MAX_CELLS = 2000;
    private static final int MAX_SOURCES = 1;
    private static final int MAX_SORTS = 3;
    private static final int MAX_NAME_LENGTH = 64;
    private static final int MAX_TEXT_LENGTH = 1000;
    private static final Pattern ITEM_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    /** A name safe to repeat in a path and a message; anything else a client sends as a key may be huge. */
    private static final Pattern PLAIN_KEY = Pattern.compile("\\w{1,64}");

    private final JsonNode root;
    private final Scope template = new Scope("模板", null, null, ReportInvalidDetails.MAX_PROBLEMS);
    private final List<Scope> sourceScopes = new ArrayList<>();
    private final List<CellScope> cellScopes = new ArrayList<>();
    private final Set<String> sourceIds = new HashSet<>();
    /** Without a readable ID somewhere, "not found" could be a consequence of that and is not reported. */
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
        item.refuseUnknownFields("templateVersion", "rowCount", "columnCount", "sources", "cells");
        if (!root.has("templateVersion")) {
            item.invalid("templateVersion", "缺少 templateVersion");
        }
        Integer rowCount = item.positiveInt("rowCount");
        Integer columnCount = item.positiveInt("columnCount");
        List<ReportTemplate.Source> sources = readSources(item);
        List<ReportTemplate.Cell> cells = readCells(item, rowCount, columnCount);

        List<ReportProblem> problems = new ArrayList<>(template.problems);
        sourceScopes.forEach(scope -> problems.addAll(scope.problems));
        cellScopes.stream()
                .sorted(Comparator.comparingInt((CellScope scope) -> scope.row).thenComparingInt(scope -> scope.column))
                .forEach(scope -> problems.addAll(scope.problems));
        if (!problems.isEmpty()) {
            throw ReportInvalidDetails.exception(problems);
        }
        return new ReportTemplate(ReportTemplate.VERSION, rowCount, columnCount, sources, cells);
    }

    private List<ReportTemplate.Source> readSources(Item parent) {
        JsonNode array = parent.array("sources", true);
        if (array == null) {
            allSourceIdsKnown = false;
            return List.of();
        }
        if (array.size() > MAX_SOURCES) {
            parent.invalid("sources", "现在最多只能有 " + MAX_SOURCES + " 个数据来源");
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
            item.refuseUnknownFields("id", "name", "datasetId", "filters");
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

    private static List<ReportTemplate.Filter> readFilters(Item source) {
        List<ReportTemplate.Filter> filters = new ArrayList<>();
        for (Item item : source.items("filters")) {
            item.refuseUnknownFields("fieldId", "operator", "values");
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
            if (fieldId != null && operator != null) {
                filters.add(new ReportTemplate.Filter(fieldId, operator, values));
            }
        }
        return filters;
    }

    private List<ReportTemplate.Cell> readCells(Item parent, Integer rowCount, Integer columnCount) {
        JsonNode array = parent.array("cells", true);
        if (array == null) {
            return List.of();
        }
        List<ReportTemplate.Cell> cells = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        Map<String, CellScope> positions = new HashMap<>();
        for (int i = 0; i < array.size(); i++) {
            JsonNode node = array.get(i);
            CellScope scope = CellScope.of(node, i);
            cellScopes.add(scope);
            allCellIdsKnown &= scope.cellId != null;
            Item item = Item.of(scope, node, "cells[" + i + "]");
            if (item == null) {
                continue;
            }
            item.refuseUnknownFields("id", "row", "column", "expand", "leftParent", "content");
            item.itemId("id");
            Integer row = item.positiveInt("row");
            Integer column = item.positiveInt("column");
            ReportTemplate.Expand expand = item.enumValue("expand", ReportTemplate.Expand.class, false);
            Parent leftParent = readParent(item);
            ReportTemplate.Content content = readContent(item);

            if (scope.cellId != null && !ids.add(scope.cellId)) {
                scope.add(item.at("id"), ReportInvalidReason.DUPLICATE, scope.label + " 和另一个格子的 ID 相同");
            }
            if (row != null && column != null) {
                CellScope other = positions.putIfAbsent(row + ":" + column, scope);
                if (other != null) {
                    scope.add(item.at(""), ReportInvalidReason.DUPLICATE, scope.label + " 有两个格子，请删掉一个",
                            other.cellId);
                }
                if (rowCount != null && columnCount != null && (row > rowCount || column > columnCount)) {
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
                cells.add(new ReportTemplate.Cell(scope.cellId, row, column, expand, leftParent, content));
            }
            scope.parentId = leftParent == null ? null : leftParent.cellId();
        }
        // The parent may come later in the list.
        for (int i = 0; allCellIdsKnown && i < cellScopes.size(); i++) {
            CellScope scope = cellScopes.get(i);
            if (scope.parentId != null && !ids.contains(scope.parentId)) {
                scope.add("cells[" + i + "].leftParent.cellId", ReportInvalidReason.PARENT_NOT_FOUND,
                        scope.label + " 的左父格不存在，请重新选择");
            }
        }
        return cells;
    }

    private static Parent readParent(Item cell) {
        if (!cell.node.has("leftParent")) {
            return null;
        }
        Item item = Item.of(cell.scope, cell.node.get("leftParent"), cell.at("leftParent"));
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

    private enum ContentType { TEXT, GROUP, DETAIL, VALUE, AGGREGATE }

    /** {@code null} after a problem. */
    private static ReportTemplate.Content readContent(Item cell) {
        Item item = Item.of(cell.scope, cell.node.get("content"), cell.at("content"));
        ContentType type = item == null ? null : item.enumValue("type", ContentType.class, true);
        if (type == null) {
            return null;
        }
        if (type == ContentType.TEXT) {
            item.refuseUnknownFields("type", "text");
            String text = item.string("text");
            if (text != null && text.indexOf('\u0000') >= 0) {
                item.invalid("text", "文字包含不允许的字符");
            } else if (text != null && length(text) > MAX_TEXT_LENGTH) {
                item.invalid("text", "文字最多 " + MAX_TEXT_LENGTH + " 个字符");
            }
            return text == null ? null : new ReportTemplate.Text(text);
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

    /** What problems belong to: the template, a source or a cell. */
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

        final int row;
        final int column;
        String parentId;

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
