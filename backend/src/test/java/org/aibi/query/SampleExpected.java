package org.aibi.query;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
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
        List<JsonNode> filters = new ArrayList<>();
        salesOrders().get("filters").forEach(filters::add);
        return filters;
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

    /** One {@code expected.json} filter as the IR condition {@code SpecToIr} (Sprint 3) will build. */
    static Condition condition(JsonNode filter) {
        ColumnRef column = column(filter.get("field").asString());
        JsonNode value = filter.get("value");
        return switch (filter.get("op").asString()) {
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
            case "BETWEEN" -> {
                LocalDate from = LocalDate.parse(value.get(0).asString());
                LocalDate to = LocalDate.parse(value.get(1).asString());
                // Both ends inclusive; on a DATETIME the IR holds >= from 00:00 AND < to + 1 00:00 (openapi.yaml Filter).
                yield column.type() == DataType.DATE ? new Condition.Between(column, from, to)
                        : new Condition.And(List.of(
                                new Condition.Compare(column, Condition.Operator.GTE, from.atStartOfDay()),
                                new Condition.Compare(column, Condition.Operator.LT, to.plusDays(1).atStartOfDay())));
            }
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
