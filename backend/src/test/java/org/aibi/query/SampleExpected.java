package org.aibi.query;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.TemporalFilters;
import org.aibi.query.result.DataType;

/**
 * {@code sample-data/expected/expected.json} (PRD US-18) for the query tests: the columns of {@code sales_orders}
 * and its filter cases as IR conditions.
 */
final class SampleExpected {

    static final Path FILE = Path.of("..", "sample-data", "expected", "expected.json");
    private static final JsonNode ROOT = JsonMapper.builder().build().readTree(FILE.toFile());

    private SampleExpected() {
    }

    static JsonNode root() {
        return ROOT;
    }

    static JsonNode salesOrders() {
        return ROOT.get("sales_orders");
    }

    static JsonNode filter(String name) {
        for (JsonNode filter : salesOrders().get("filters")) {
            if (filter.get("name").asString().equals(name)) {
                return filter;
            }
        }
        throw new IllegalArgumentException("no filter " + name + " in expected.json");
    }

    /** Every filter case of {@code sales_orders.filters}. */
    static List<JsonNode> filters() {
        return list(salesOrders().get("filters"));
    }

    /** Every case of {@code sales_orders.date_filters}: {@code order_date} and {@code order_time} (#96). */
    static List<JsonNode> dateFilters() {
        return list(salesOrders().get("date_filters"));
    }

    /** {@code filters} and {@code date_filters}: totals that do not depend on the session time zone. */
    static List<JsonNode> allFilters() {
        List<JsonNode> all = new ArrayList<>(filters());
        all.addAll(dateFilters());
        return all;
    }

    /** {@code sales_orders.paid_at.filters}: results per session time zone, under {@code UTC} and {@code Asia/Shanghai}. */
    static List<JsonNode> paidAtFilters() {
        return list(salesOrders().get("paid_at").get("filters"));
    }

    /** {@code sales_orders.boundary_rows} (#96, #97). */
    static List<JsonNode> boundaryRows() {
        return list(salesOrders().get("boundary_rows"));
    }

    private static List<JsonNode> list(JsonNode array) {
        List<JsonNode> list = new ArrayList<>();
        array.forEach(list::add);
        return list;
    }

    static Map<String, ColumnRef> salesOrdersColumns() {
        Map<String, ColumnRef> columns = new HashMap<>();
        for (JsonNode c : ROOT.get("tables").get("sales_orders").get("columns")) {
            String name = c.get("name").asString();
            columns.put(name, new ColumnRef(name, DataType.valueOf(c.get("systemType").asString()), c.get("tzAware").asBoolean()));
        }
        return columns;
    }

    static ColumnRef column(String name) {
        ColumnRef column = salesOrdersColumns().get(name);
        if (column == null) {
            throw new IllegalArgumentException("no column " + name + " in sales_orders");
        }
        return column;
    }

    /**
     * One {@code expected.json} filter as the IR condition {@code SpecToIr} (Sprint 3) will build: values of date
     * columns go through {@link TemporalFilters} (US-24), so a date-only value on a {@code DATETIME} becomes the
     * half-open range of openapi.yaml {@code Filter}.
     */
    static Condition condition(JsonNode filter) {
        ColumnRef column = column(filter.get("field").asString());
        JsonNode value = filter.get("value");
        String op = filter.get("op").asString();
        if (column.type().isTemporal() && !op.startsWith("IS_")) {
            List<String> values = new ArrayList<>();
            if (value.isArray()) {
                value.forEach(v -> values.add(v.asString()));
            } else {
                values.add(value.asString());
            }
            return TemporalFilters.condition(column, TemporalFilters.Operator.valueOf(op), values);
        }
        return switch (op) {
            case "CONTAINS" -> new Condition.Contains(column, value.asString());
            case "EQ" -> new Condition.Compare(column, Condition.Operator.EQ,
                    column.type() == DataType.BOOLEAN ? (Object) value.asBoolean() : value.asString());
            case "IN" -> {
                List<Object> values = new ArrayList<>();
                value.forEach(v -> values.add(v.asString()));
                yield new Condition.In(column, values, false);
            }
            case "IS_NULL" -> new Condition.IsNull(column, false);
            case "IS_NOT_NULL" -> new Condition.IsNull(column, true);
            default -> throw new IllegalArgumentException("unknown op in expected.json: " + filter.get("op"));
        };
    }

    /** A JSON number or numeric string as {@code BigDecimal}; {@code null} stays {@code null}. */
    static BigDecimal decimal(JsonNode value) {
        return value == null || value.isNull() ? null : new BigDecimal(value.asString());
    }

    /** A JSON string, {@code null} for JSON null. */
    static String string(JsonNode value) {
        return value == null || value.isNull() ? null : value.asString();
    }
}
