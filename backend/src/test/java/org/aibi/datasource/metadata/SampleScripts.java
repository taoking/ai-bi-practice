package org.aibi.datasource.metadata;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The sample databases as their init scripts define them (PRD US-16 "与示例库初始化脚本一致"): tables with their
 * columns in order and NOT NULL flags, read from {@code sample-data/pg|mysql/10-schema-and-data.sql}, and views; the
 * system type of each column from {@code expected.json}, which the same generator wrote.
 */
final class SampleScripts {

    static final Path SAMPLE = Path.of("..", "sample-data").toAbsolutePath().normalize();

    private static final Pattern PG_TABLE = Pattern.compile("CREATE TABLE sample\\.(\\w+) \\((.*?)\\n\\);", Pattern.DOTALL);
    private static final Pattern MYSQL_TABLE = Pattern.compile("CREATE TABLE (\\w+) \\((.*?)\\n\\) ENGINE", Pattern.DOTALL);
    private static final Pattern PG_COLUMN = Pattern.compile("^\\s+\"(.+?)\" (.+?),?$");
    private static final Pattern MYSQL_COLUMN = Pattern.compile("^\\s+`(.+?)` (.+?),?$");
    private static final Pattern VIEW = Pattern.compile("CREATE VIEW (?:sample\\.)?(\\w+) AS");

    private SampleScripts() {
    }

    /** A column as the script declares it. */
    record ScriptColumn(String name, String declaration, boolean notNull) {
    }

    /** Tables (in script order) and views of one sample database. */
    record Schema(Map<String, List<ScriptColumn>> tables, List<String> views) {

        /** Every table and view name in code point order, as the sync orders them. */
        List<String> relationNames() {
            TreeSet<String> names = new TreeSet<>(tables.keySet());
            names.addAll(views);
            return List.copyOf(names);
        }
    }

    static Schema postgres() {
        return parse(SAMPLE.resolve("pg/10-schema-and-data.sql"), PG_TABLE, PG_COLUMN);
    }

    static Schema mysql() {
        return parse(SAMPLE.resolve("mysql/10-schema-and-data.sql"), MYSQL_TABLE, MYSQL_COLUMN);
    }

    /** {@code expected.json} {@code tables.<table>.columns[].systemType}, in order. */
    static List<String> systemTypes(String table) {
        return systemTypes(table, "");
    }

    static List<String> systemTypes(String table, String engine) {
        JsonNode root = JsonMapper.builder().build().readTree(SAMPLE.resolve("expected/expected.json").toFile());
        List<String> types = new ArrayList<>();
        root.get("tables").get(table).get("columns").forEach(c -> {
            JsonNode override = c.path("systemTypeByEngine").path(engine);
            types.add((override.isMissingNode() ? c.get("systemType") : override).asString());
        });
        return types;
    }

    /** Column count over all tables and views of {@code expected.json}. */
    static int expectedColumnCount() {
        JsonNode root = JsonMapper.builder().build().readTree(SAMPLE.resolve("expected/expected.json").toFile());
        int[] count = {0};
        root.get("tables").forEach(t -> count[0] += t.get("columns").size());
        return count[0];
    }

    private static Schema parse(Path file, Pattern tablePattern, Pattern columnPattern) {
        String sql;
        try {
            sql = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Map<String, List<ScriptColumn>> tables = new LinkedHashMap<>();
        Matcher table = tablePattern.matcher(sql);
        while (table.find()) {
            List<ScriptColumn> columns = new ArrayList<>();
            for (String line : table.group(2).split("\n")) {
                Matcher column = columnPattern.matcher(line);
                if (column.matches()) {
                    String declaration = column.group(2);
                    columns.add(new ScriptColumn(column.group(1), declaration, declaration.contains("NOT NULL")));
                }
            }
            tables.put(table.group(1), columns);
        }
        List<String> views = new ArrayList<>();
        Matcher view = VIEW.matcher(sql);
        while (view.find()) {
            views.add(view.group(1));
        }
        return new Schema(tables, views);
    }
}
