package org.aibi.query.plan;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.SortKey;
import org.aibi.query.ir.Source;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.sql.dialect.Dialect;
import org.aibi.query.sqlguard.SqlGuard;

/**
 * The sample IRs of {@code src/test/resources/ir-samples/} (架构 §6, ADR-003 "测试要求"): one JSON file per IR
 * shape, shared by the golden SQL tests of every dialect and the integration tests on the sample databases.
 *
 * <pre>
 * {
 *   "description": "...",
 *   "columns": { "region": "STRING", "paid_at": "DATETIME_TZ", ... },   // name → system type
 *   "source": { "schema": "sample", "table": "sales_orders" },
 *   "projection": { "detail": ["region", ...] }
 *              or { "dimensions": [{ "column": "region", "timeGrain": "MONTH" }], "measures": [{ "column": "amount", "aggregation": "SUM" }] },
 *              the latter with "ranked": true for a pivot level (on MySQL and MariaDB with counts of long texts),
 *   "filter": { "op": "EQ" | "NE" | "GT" | "GTE" | "LT" | "LTE" | "CONTAINS", "column": "...", "value": ... }
 *          | { "op": "BETWEEN" | "IN" | "NOT_IN", "column": "...", "values": [...] }
 *          | { "op": "IS_NULL" | "IS_NOT_NULL", "column": "..." }
 *          | { "op": "AND" | "OR", "conditions": [...] } | { "op": "NOT", "condition": {...} },
 *   "sorts": [{ "output": 0, "direction": "DESC" }],
 *   "limit": 100
 * }
 * </pre>
 * Values follow the column type: strings, integers, {@code DECIMAL} as a string or an integer, dates and
 * date-times as ISO strings, booleans. {@code "filter"} and {@code "sorts"} may be left out.
 */
public final class IrSamples {

    public static final Path DIRECTORY = Path.of("src", "test", "resources", "ir-samples");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final SqlGuard SQL_GUARD = new SqlGuard();

    private IrSamples() {
    }

    /** Sample names (file names without {@code .json}), sorted. */
    public static List<String> names() {
        try (Stream<Path> files = Files.list(DIRECTORY)) {
            return files.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".json"))
                    .map(n -> n.substring(0, n.length() - ".json".length())).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The sample {@code name} as an IR on {@code datasourceId} (PostgreSQL dialect for SQL dataset sources). */
    public static QueryIr load(String name, long datasourceId) {
        return load(name, datasourceId, DatabaseKind.POSTGRESQL);
    }

    /** The sample {@code name} as an IR on {@code datasourceId} for {@code kind}. */
    public static QueryIr load(String name, long datasourceId, DatabaseKind kind) {
        JsonNode root = JSON.readTree(DIRECTORY.resolve(name + ".json").toFile());
        Map<String, ColumnRef> columns = new HashMap<>();
        root.path("columns").properties().forEach(e -> columns.put(e.getKey(), column(e.getKey(), e.getValue().asString())));
        Reader reader = new Reader(columns, Dialect.forKind(kind).capabilities().sortsTextPrefix());
        JsonNode sourceNode = root.required("source");
        Source source;
        if (sourceNode.has("sql")) {
            JsonNode sqlNode = sourceNode.get("sql");
            String sqlText = sqlNode.isObject()
                    ? sqlNode.required(kind == DatabaseKind.POSTGRESQL ? "postgres" : "mysql").asString()
                    : sqlNode.asString();
            source = new Source.SqlDataset(SQL_GUARD.validate(sqlText, kind));
        } else {
            source = new Source.Table(sourceNode.required("schema").asString(), sourceNode.required("table").asString());
        }
        List<SortKey> sorts = new ArrayList<>();
        for (JsonNode sort : root.path("sorts")) {
            sorts.add(new SortKey(sort.required("output").asInt(), SortKey.Direction.valueOf(sort.required("direction").asString())));
        }
        Condition filter = root.has("filter") ? reader.condition(root.get("filter")) : Condition.none();
        return new QueryIr(datasourceId, source, reader.projection(root.required("projection")), filter, sorts,
                root.required("limit").asInt());
    }

    private static ColumnRef column(String name, String type) {
        return type.equals("DATETIME_TZ") ? new ColumnRef(name, DataType.DATETIME, true) : ColumnRef.of(name, DataType.valueOf(type));
    }

    private record Reader(Map<String, ColumnRef> columns, boolean countLongTexts) {

        ColumnRef column(JsonNode name) {
            ColumnRef column = columns.get(name.asString());
            if (column == null) {
                throw new IllegalArgumentException("column not declared in \"columns\": " + name.asString());
            }
            return column;
        }

        Projection projection(JsonNode node) {
            if (node.path("all").asBoolean(false)) {
                return Projection.AllColumns.INSTANCE;
            }
            if (node.has("detail")) {
                List<ColumnRef> detail = new ArrayList<>();
                node.get("detail").forEach(c -> detail.add(column(c)));
                return new Projection.Detail(detail);
            }
            List<Projection.Dimension> dimensions = new ArrayList<>();
            for (JsonNode d : node.path("dimensions")) {
                TimeGrain grain = d.has("timeGrain") ? TimeGrain.valueOf(d.get("timeGrain").asString()) : null;
                dimensions.add(new Projection.Dimension(column(d.required("column")), grain));
            }
            List<Projection.Measure> measures = new ArrayList<>();
            for (JsonNode m : node.path("measures")) {
                measures.add(new Projection.Measure(column(m.required("column")), Aggregation.valueOf(m.required("aggregation").asString())));
            }
            Projection.Aggregated aggregated = new Projection.Aggregated(dimensions, measures);
            return node.path("ranked").asBoolean(false) ? new Projection.Ranked(aggregated, countLongTexts) : aggregated;
        }

        Condition condition(JsonNode node) {
            String op = node.required("op").asString();
            return switch (op) {
                case "EQ", "NE", "GT", "GTE", "LT", "LTE" -> {
                    ColumnRef column = column(node.required("column"));
                    yield new Condition.Compare(column, Condition.Operator.valueOf(op), value(column, node.required("value")));
                }
                case "CONTAINS" -> new Condition.Contains(column(node.required("column")), node.required("value").asString());
                case "BETWEEN" -> {
                    ColumnRef column = column(node.required("column"));
                    JsonNode values = node.required("values");
                    yield new Condition.Between(column, value(column, values.get(0)), value(column, values.get(1)));
                }
                case "IN", "NOT_IN" -> {
                    ColumnRef column = column(node.required("column"));
                    List<Object> values = new ArrayList<>();
                    node.required("values").forEach(v -> values.add(value(column, v)));
                    yield new Condition.In(column, values, op.equals("NOT_IN"));
                }
                case "IS_NULL", "IS_NOT_NULL" -> new Condition.IsNull(column(node.required("column")), op.equals("IS_NOT_NULL"));
                case "AND", "OR" -> {
                    List<Condition> conditions = new ArrayList<>();
                    node.required("conditions").forEach(c -> conditions.add(condition(c)));
                    yield op.equals("AND") ? new Condition.And(conditions) : new Condition.Or(conditions);
                }
                case "NOT" -> new Condition.Not(condition(node.required("condition")));
                default -> throw new IllegalArgumentException("unknown op " + op);
            };
        }

        static Object value(ColumnRef column, JsonNode value) {
            return switch (column.type()) {
                case STRING -> value.asString();
                case INTEGER -> value.asLong();
                case DECIMAL -> value.isIntegralNumber() ? (Object) value.asLong() : new BigDecimal(value.asString());
                case DATE -> LocalDate.parse(value.asString());
                case DATETIME -> LocalDateTime.parse(value.asString());
                case BOOLEAN -> value.asBoolean();
                case UNKNOWN -> throw new IllegalArgumentException("UNKNOWN columns cannot be filtered");
            };
        }
    }
}
