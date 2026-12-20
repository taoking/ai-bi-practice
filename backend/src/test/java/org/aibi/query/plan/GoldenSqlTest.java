package org.aibi.query.plan;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import tools.jackson.databind.json.JsonMapper;

import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.sql.render.RenderedSql;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Snapshot of the SQL text and bind values of every sample IR per dialect (ADR-003 "测试要求", PRD US-21 last
 * item), so that a change to SQL generation shows up in review as a diff of {@code src/test/resources/sql-golden/}.
 *
 * <p>After an intended change, regenerate with {@code ./mvnw -B test -Dtest=GoldenSqlTest -Dgolden.update=true}
 * and commit the files together with the change.
 */
class GoldenSqlTest {

    static final Path GOLDEN = Path.of("src", "test", "resources", "sql-golden");
    static final boolean UPDATE = Boolean.getBoolean("golden.update");
    /** Directory per dialect. */
    static final Map<String, DatabaseKind> DIALECTS = Map.of("postgres", DatabaseKind.POSTGRESQL,
            "mysql", DatabaseKind.MYSQL, "mariadb", DatabaseKind.MARIADB);
    /** ADR-007: the AVG precision is fixed by the MySQL session, never by casting in generated SQL. */
    static final List<Pattern> FORBIDDEN = List.of(
            Pattern.compile("CAST\\s*\\(.*\\bAS\\s+DOUBLE\\b", Pattern.CASE_INSENSITIVE | Pattern.DOTALL),
            Pattern.compile("DECIMAL\\s*\\(\\s*65\\s*,\\s*30\\s*\\)", Pattern.CASE_INSENSITIVE));

    static final JsonMapper JSON = JsonMapper.builder().build();
    final AstSqlGenerator generator = new AstSqlGenerator();

    static Stream<Arguments> cases() {
        return DIALECTS.keySet().stream().sorted()
                .flatMap(dialect -> IrSamples.names().stream().map(name -> Arguments.of(dialect, name)));
    }

    @ParameterizedTest(name = "{0}/{1}")
    @MethodSource("cases")
    void sqlAndParamsMatchTheGoldenFiles(String dialect, String name) throws IOException {
        DatabaseKind kind = DIALECTS.get(dialect);
        QueryIr ir = IrSamples.load(name, 1, kind);
        RenderedSql rendered = generator.generate(ir, kind);
        String sql = rendered.sql() + "\n";
        String params = describe(rendered.params());
        Path sqlFile = GOLDEN.resolve(dialect).resolve(name + ".sql");
        Path paramsFile = GOLDEN.resolve(dialect).resolve(name + ".params.json");

        if (UPDATE) {
            Files.createDirectories(sqlFile.getParent());
            Files.writeString(sqlFile, sql, StandardCharsets.UTF_8);
            Files.writeString(paramsFile, params, StandardCharsets.UTF_8);
        }

        assertThat(sqlFile).as("golden file missing; run with -Dgolden.update=true").exists();
        assertThat(Files.readString(sqlFile, StandardCharsets.UTF_8)).isEqualTo(sql);
        assertThat(Files.readString(paramsFile, StandardCharsets.UTF_8)).isEqualTo(params);
        assertThat(RenderedSql.placeholderCount(rendered.sql())).isEqualTo(rendered.params().size());
    }

    /** Every golden file belongs to a sample: a removed or renamed sample takes its files with it. */
    @Test
    void noGoldenFileWithoutASample() throws IOException {
        List<String> samples = IrSamples.names();
        List<String> orphans = new ArrayList<>();
        for (Path file : goldenFiles()) {
            String fileName = file.getFileName().toString();
            String sample = fileName.replaceFirst("(\\.params\\.json|\\.sql)$", "");
            if (!samples.contains(sample) || !DIALECTS.containsKey(file.getParent().getFileName().toString())) {
                orphans.add(GOLDEN.relativize(file).toString());
            }
        }
        assertThat(orphans).isEmpty();
    }

    @Test
    void noGoldenSqlCastsForAvgPrecision() throws IOException {
        List<Path> files = goldenFiles();
        assertThat(files).isNotEmpty();
        for (Path file : files) {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            for (Pattern forbidden : FORBIDDEN) {
                assertThat(forbidden.matcher(text).find()).as("%s matches %s (ADR-007)", file, forbidden).isFalse();
            }
        }
    }

    @Test
    void theForbiddenPatternsCatchWhatAdr007Forbids() {
        assertThat(FORBIDDEN.get(0).matcher("SELECT AVG(CAST(\"quantity\" AS DOUBLE)) FROM t").find()).isTrue();
        assertThat(FORBIDDEN.get(0).matcher("select avg(cast(`q` as double precision)) from t").find()).isTrue();
        assertThat(FORBIDDEN.get(1).matcher("AVG(CAST(`q` AS DECIMAL(65, 30)))").find()).isTrue();
        assertThat(FORBIDDEN.get(0).matcher("SELECT AVG(\"quantity\") FROM t").find()).isFalse();
    }

    static List<Path> goldenFiles() throws IOException {
        try (Stream<Path> files = Files.walk(GOLDEN)) {
            return files.filter(Files::isRegularFile).sorted().toList();
        }
    }

    /**
     * Bind values with their Java type, so a {@code Long} 5 and a {@code String} "5" differ in the snapshot: a JSON
     * array with one value per line.
     */
    static String describe(List<Object> params) {
        StringJoiner lines = new StringJoiner(",\n", "[\n", "\n]\n").setEmptyValue("[]\n");
        for (Object p : params) {
            lines.add("  " + JSON.writeValueAsString(new GoldenParam(p.getClass().getSimpleName(),
                    p instanceof BigDecimal d ? d.toPlainString() : String.valueOf(p))));
        }
        return lines.toString();
    }

    record GoldenParam(String type, String value) {
    }
}
