package org.aibi.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.type.DataType;
import org.aibi.common.security.Role;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.datasource.connect.DriverDataSourceFactory;
import org.aibi.datasource.pool.DatasourcePoolRegistry;
import org.aibi.datasource.session.ReadOnlySession;
import org.aibi.datasource.test.ConnectionTestResult;
import org.aibi.datasource.test.ConnectionTester;
import org.aibi.query.QueryService;
import org.aibi.query.request.ChartQuery;
import org.aibi.query.request.FieldValuesQuery;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.request.ReportSourcesQuery;
import org.aibi.query.request.ReportSourcesQuery.Alignment;
import org.aibi.query.request.ReportSourcesQuery.SourceQuery;
import org.aibi.query.request.ReportTimeBudget;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.QueryResult;
import org.aibi.query.result.ReportKeyDetails;
import org.aibi.query.result.ReportRows;
import org.aibi.query.spi.FieldRole;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.support.SampleMysql;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import tools.jackson.databind.json.JsonMapper;

/**
 * Texts that a SQL dataset computes without a text column take the collation of the connection, which is the default of
 * the database (架构 §2.6.7, §2.7.1, #600). Each {@link Db} is a database of its own with that default.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
class ComputedTextCollationIT {

    static final JsonMapper JSON = JsonMapper.builder().build();

    static final long KEY = 1;
    static final long GRP = 2;
    static final long AMOUNT = 3;
    /** Differ in case, a trailing space, an accent, or only as emoji. The amount of row {@code i} is {@code 1 << i}. */
    static final List<String> TEXTS = List.of("East", "EAST", "East ", "中文", "😀", "😡", "é", "e");

    /** @param groups what the {@link #TEXTS} are grouped into, in their order; the sums of the amounts */
    record Db(DatabaseKind kind, String collation, List<Long> groups) {

        String charset() {
            return collation.substring(0, collation.indexOf('_'));
        }

        boolean utf8mb4() {
            return charset().equals("utf8mb4");
        }

        String name() {
            return "t600_" + collation;
        }

        ConnectionSpec reader() {
            ConnectionSpec sample = kind == DatabaseKind.MYSQL
                    ? SampleMysql.spec(SampleMysql.READER, SampleMysql.READER_PASSWORD) : SampleMariaDb.reader();
            return new ConnectionSpec(kind, sample.host(), sample.port(), name(), sample.username(), sample.password(),
                    ZoneId.of("UTC"));
        }

        @Override
        public String toString() {
            return kind + " " + collation;
        }
    }

    static final List<Db> DATABASES = List.of(
            new Db(DatabaseKind.MYSQL, "utf8mb4_0900_ai_ci", List.of(16L, 32L, 192L, 3L, 4L, 8L)),
            new Db(DatabaseKind.MYSQL, "utf8mb4_general_ci", List.of(192L, 7L, 8L, 48L)),
            new Db(DatabaseKind.MYSQL, "utf8mb4_unicode_ci", List.of(192L, 7L, 8L, 48L)),
            new Db(DatabaseKind.MYSQL, "utf8mb4_bin", List.of(2L, 5L, 128L, 64L, 8L, 16L, 32L)),
            new Db(DatabaseKind.MARIADB, "utf8mb4_uca1400_ai_ci", List.of(16L, 32L, 192L, 7L, 8L)),
            new Db(DatabaseKind.MARIADB, "utf8mb4_unicode_ci", List.of(192L, 7L, 8L, 48L)),
            new Db(DatabaseKind.MARIADB, "utf8mb4_general_ci", List.of(192L, 7L, 8L, 48L)),
            new Db(DatabaseKind.MARIADB, "utf8mb4_bin", List.of(2L, 5L, 128L, 64L, 8L, 16L, 32L)),
            // Computed texts are grouped as by the collation that the driver asks for.
            new Db(DatabaseKind.MYSQL, "latin1_swedish_ci", List.of(16L, 32L, 192L, 3L, 4L, 8L)),
            new Db(DatabaseKind.MYSQL, "utf8mb3_general_ci", List.of(16L, 32L, 192L, 3L, 4L, 8L)),
            new Db(DatabaseKind.MARIADB, "latin1_swedish_ci", List.of(16L, 32L, 192L, 7L, 8L)),
            new Db(DatabaseKind.MARIADB, "utf8mb3_general_ci", List.of(16L, 32L, 192L, 7L, 8L)));

    static final Map<Db, Long> DATASOURCES = new HashMap<>();

    static Stream<Db> utf8mb4Databases() {
        return DATABASES.stream().filter(Db::utf8mb4);
    }

    static Stream<Db> otherDatabases() {
        return DATABASES.stream().filter(db -> !db.utf8mb4());
    }

    static Stream<Db> allDatabases() {
        return DATABASES.stream();
    }

    @Autowired
    QueryService queries;

    @Autowired
    DatasourcePoolRegistry pools;

    @Autowired
    ConnectionTester tester;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

    @MockitoBean
    DatasetLookup lookup;

    final Map<Long, DatasetLookup.Dataset> datasets = new HashMap<>();

    // ---- setup ---------------------------------------------------------------------------------------------------------

    @BeforeAll
    static void createDatabases() throws SQLException {
        for (Db db : DATABASES) {
            String name = db.name();
            String opposite = db.collation().equals("utf8mb4_bin") ? "utf8mb4_general_ci" : "utf8mb4_bin";
            List<String> sql = new ArrayList<>(List.of("DROP DATABASE IF EXISTS " + name,
                    "CREATE DATABASE " + name + " CHARACTER SET " + db.charset() + " COLLATE " + db.collation(),
                    "GRANT SELECT ON `" + name.replace("_", "\\_") + "`.* TO 'bi_reader'@'%'",
                    // Without options, so with the default of the database; that of latin1 cannot store the texts.
                    "CREATE TABLE " + name + ".texts (id int, k varchar(20), grp varchar(20), amount int)"
                            + (db.utf8mb4() ? "" : " CHARACTER SET utf8mb4"),
                    "CREATE TABLE " + name + ".link (k varchar(20), grp varchar(20), amount int)"
                            + (db.utf8mb4() ? "" : " CHARACTER SET utf8mb4"),
                    "CREATE TABLE " + name + ".opposite (k varchar(20), grp varchar(20), amount int)"
                            + " CHARACTER SET utf8mb4 COLLATE " + opposite));
            for (int i = 0; i < TEXTS.size(); i++) {
                sql.add("INSERT INTO " + name + ".texts VALUES (" + i + ", '" + TEXTS.get(i) + "', '" + (i % 2 == 0 ? "x" : "y")
                        + "', " + (1 << i) + ")");
            }
            for (String table : List.of("link", "opposite")) {
                sql.add("INSERT INTO " + name + "." + table + " VALUES ('华东', 'x', 1), ('其他', 'x', 2), ('2026-01', 'x', 4),"
                        + " ('1', 'x', 8)");
            }
            asSuperuser(db.kind(), sql);
        }
    }

    @AfterAll
    static void dropDatabases() throws SQLException {
        for (Db db : DATABASES) {
            asSuperuser(db.kind(), List.of("DROP DATABASE IF EXISTS " + db.name(),
                    "REVOKE SELECT ON `" + db.name().replace("_", "\\_") + "`.* FROM 'bi_reader'@'%'"));
        }
        DATASOURCES.clear();
    }

    static void asSuperuser(DatabaseKind kind, List<String> statements) throws SQLException {
        try (Connection connection = kind == DatabaseKind.MYSQL
                ? SampleMysql.raw(SampleMysql.SUPERUSER, SampleMysql.SUPERUSER_PASSWORD) : SampleMariaDb.admin();
                Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    @BeforeEach
    void datasets() {
        when(lookup.find(anyLong())).thenAnswer(call -> Optional.ofNullable(datasets.get(call.<Long>getArgument(0))));
    }

    long datasource(Db db) {
        return DATASOURCES.computeIfAbsent(db, d -> {
            ConnectionSpec spec = d.reader();
            return jdbc.sql("""
                    INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                            privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(),
                            (SELECT id FROM app_user WHERE username = ?), now(), now())
                    RETURNING id""")
                    .params("t600-" + d + "-" + System.nanoTime(), d.kind().name(), spec.host(), spec.port(), spec.database(),
                            spec.username(), cipher.encrypt(spec.password()), TestcontainersConfig.ADMIN_USERNAME)
                    .query(Long.class).single();
        });
    }

    static final List<DatasetLookup.Field> FIELDS = List.of(field(KEY, "k", DataType.STRING),
            field(GRP, "grp", DataType.STRING), field(AMOUNT, "amount", DataType.INTEGER));

    static DatasetLookup.Field field(long id, String name, DataType type) {
        return new DatasetLookup.Field(id, name, (int) id, type, false, name, FieldRole.DIMENSION, null, false);
    }

    long table(Db db, String name) {
        long id = datasets.size() + 1;
        datasets.put(id, new DatasetLookup.Dataset(id, datasource(db), DatasetKind.TABLE, db.name(), name, null, FIELDS));
        return id;
    }

    long sql(Db db, String sql) {
        long id = datasets.size() + 1;
        datasets.put(id, new DatasetLookup.Dataset(id, datasource(db), DatasetKind.SQL, null, null, sql, FIELDS));
        return id;
    }

    /** The {@link #TEXTS} as constants, chosen by a number. */
    long computedTexts(Db db) {
        StringBuilder key = new StringBuilder("CASE id");
        for (int i = 0; i < TEXTS.size(); i++) {
            key.append(" WHEN ").append(i).append(" THEN '").append(TEXTS.get(i)).append("'");
        }
        return sql(db, "SELECT " + key + " END AS k, grp, amount FROM texts");
    }

    // ---- links between sources ---------------------------------------------------------------------------------------

    static final Duration BUDGET = Duration.ofSeconds(30);

    static ReportQuery byKey(long dataset) {
        return new ReportQuery(QueryEntry.REPORT_DATA, dataset, List.of(),
                List.of(new ReportQuery.Group("a1", KEY, null, SortDirection.ASC)),
                List.of(new ReportQuery.Aggregates(List.of("a1"), List.of(new ReportQuery.Measure("b1", AMOUNT,
                        Aggregation.SUM)))), false);
    }

    Map<String, ReportRows> link(long owner, long linked) {
        return queries.runReport(new ReportSourcesQuery(List.of(new SourceQuery("s0", byKey(owner)),
                new SourceQuery("s1", byKey(linked))), List.of(new Alignment("a1", "s0", List.of("s1"))),
                new ReportTimeBudget(BUDGET)), QueryContext.ofReport(1, Role.EDITOR, QueryEntry.REPORT_DATA, 7L));
    }

    /** The sums of the linked source by the text of the group. */
    static Map<Object, Long> sums(Map<String, ReportRows> result) {
        ReportRows linked = result.get("s1");
        Map<Object, Long> sums = new HashMap<>();
        linked.levels().getFirst().rows().forEach(row -> sums.put(linked.groupValues().get("a1")[row.numbers()[0] - 1],
                ((Number) row.values()[0]).longValue()));
        return sums;
    }

    void assertMismatch(long owner, long linked) {
        ApiException e = catchThrowableOfType(ApiException.class, () -> link(owner, linked));
        assertThat(e).isNotNull();
        assertThat(e.code()).as(e.getMessage()).isEqualTo(ErrorCode.REPORT_DATA_INVALID);
        assertThat(e.details()).isEqualTo(new ReportKeyDetails(ReportKeyDetails.KEY_COLLATION_MISMATCH, "a1", "s1"));
    }

    /** An expression without a text column, and the group of {@code link} that its rows belong to. */
    static final Map<String, List<String>> COMPUTED = Map.of(
            "'华东'", List.of("华东"),
            "CASE WHEN amount < 4 THEN '华东' ELSE '其他' END", List.of("华东", "其他"),
            "DATE_FORMAT(CAST('2026-01-15' AS DATE), '%Y-%m')", List.of("2026-01"),
            "CAST(id - id + 1 AS CHAR)", List.of("1"),
            "CONCAT(id - id + 1, '')", List.of("1"));

    @ParameterizedTest
    @MethodSource("utf8mb4Databases")
    void computedTextsLinkToColumnsOfTheDefaultCollation(Db db) {
        long table = table(db, "link");
        COMPUTED.forEach((expression, keys) -> {
            long computed = sql(db, "SELECT " + expression + " AS k, grp, amount FROM texts");

            Map<String, ReportRows> result = link(table, computed);

            // Every group of the computed source is one of the table's four, so it gets no number of its own.
            Object[] owned = result.get("s0").groupValues().get("a1");
            assertThat(owned).as(expression).hasSize(4);
            assertThat(owned).as(expression).startsWith(result.get("s1").groupValues().get("a1"));
            assertThat(sums(result)).as(expression).isEqualTo(keys.size() == 1 ? Map.of(keys.getFirst(), 255L)
                    : Map.of(keys.getFirst(), 3L, keys.getLast(), 252L));
            // The other way round, the table's groups that are not computed come after those that are.
            assertThat(link(computed, table).get("s1").groupValues().get("a1")).as(expression).hasSize(4)
                    .startsWith(link(computed, computed).get("s0").groupValues().get("a1"));
        });
    }

    @ParameterizedTest
    @MethodSource("utf8mb4Databases")
    void columnsOfAnotherCollationAreStillNotCompared(Db db) {
        long opposite = table(db, "opposite");
        assertMismatch(table(db, "link"), opposite);
        for (String expression : COMPUTED.keySet()) {
            long computed = sql(db, "SELECT " + expression + " AS k, grp, amount FROM texts");
            assertMismatch(opposite, computed);
            assertMismatch(computed, opposite);
        }
    }

    // ---- results of a single source ------------------------------------------------------------------------------------

    static long number(Object value) {
        return value == null ? 0 : ((Number) value).longValue();
    }

    QueryResult chart(String type, long dataset, String series, String filters) {
        return queries.run(ChartQuery.data(JSON.readTree("{\"specVersion\": 1, \"chartType\": \"" + type + "\", \"datasetId\": "
                + dataset + ", \"dimensions\": [{\"fieldId\": 1}], " + series
                + "\"measures\": [{\"fieldId\": 3, \"aggregation\": \"SUM\"}], \"filters\": [" + filters + "]}")),
                new QueryContext(1, Role.EDITOR, QueryEntry.CHART_DATA));
    }

    /** The sum of what passes the filter, so which rows. */
    long filtered(long dataset, String operator, String... values) {
        String filter = "{\"fieldId\": 1, \"operator\": \"" + operator + "\", \"values\": " + JSON.writeValueAsString(values) + "}";
        return chart("BAR", dataset, "", filter).rows().stream().mapToLong(row -> number(row.get(1))).sum();
    }

    /** The amounts of the rows that a value stands for; which of the texts of a group is shown is up to the database. */
    static long groupOf(Object value, List<Long> groups) {
        long amount = 1L << TEXTS.indexOf((String) value);
        return groups.stream().filter(group -> (group & amount) != 0).findFirst().orElseThrow();
    }

    List<Long> candidates(long dataset, String search, List<Long> groups) {
        return queries.listFieldValues(FieldValuesQuery.dataset(dataset, KEY, search),
                new QueryContext(1, Role.EDITOR, QueryEntry.FIELD_VALUES)).values().stream().map(v -> groupOf(v, groups)).toList();
    }

    /** What charts, filters, candidate values, pivot tables and reports make of the {@link #TEXTS}. */
    List<String> results(long dataset) {
        List<String> lines = new ArrayList<>();
        List<Long> groups = chart("BAR", dataset, "", "").rows().stream().map(row -> number(row.get(1))).toList();
        lines.add("chart " + groups);
        lines.add("= " + TEXTS.stream().map(text -> filtered(dataset, "EQ", text)).toList());
        lines.add("in " + filtered(dataset, "IN", "east", "😀"));
        lines.add("not in " + filtered(dataset, "NOT_IN", "east", "😀"));
        lines.add("contains " + TEXTS.stream().map(text -> filtered(dataset, "CONTAINS", text)).toList());
        lines.add("candidates " + candidates(dataset, null, groups));
        lines.add("candidates EAST " + candidates(dataset, "EAST", groups));
        QueryResult pivot = chart("PIVOT", dataset, "\"series\": [{\"fieldId\": 2}], ", "");
        lines.add("pivot " + pivot.rows().stream().map(row -> row.get(1) + "=" + number(row.get(2))).toList());
        lines.add("pivot totals " + pivot.totals().stream().map(total -> total.rows().stream()
                .map(row -> number(row.getLast())).toList()).toList());
        ReportRows report = queries.runReport(byKey(dataset), QueryContext.ofReport(1, Role.EDITOR, QueryEntry.REPORT_DATA, 7L));
        lines.add("report " + report.levels().getFirst().rows().stream()
                .map(row -> Arrays.toString(row.numbers()) + "=" + number(row.values()[0])).toList());
        return lines;
    }

    static String report(List<Long> groups) {
        return "report " + IntStream.range(0, groups.size()).mapToObj(i -> "[" + (i + 1) + "]=" + groups.get(i)).toList();
    }

    /** The computed texts are treated exactly as stored ones, and those as they always were. */
    @ParameterizedTest
    @MethodSource("utf8mb4Databases")
    void computedTextsGiveTheSameResultsAsStoredOnes(Db db) {
        List<String> stored = results(table(db, "texts"));

        assertThat(stored).endsWith(report(db.groups()));
        assertThat(results(computedTexts(db))).isEqualTo(stored);
    }

    /** With {@code latin1}, Chinese texts and emoji would turn into question marks. */
    @ParameterizedTest
    @MethodSource("otherDatabases")
    void nothingChangesWhenTheDatabaseIsNotUtf8mb4(Db db) throws SQLException {
        String variables = "SELECT @@character_set_connection, @@collation_connection";
        List<String> driver;
        try (Connection connection = new DriverDataSourceFactory().create(db.reader(), BUDGET, BUDGET).getConnection()) {
            driver = read(connection, variables);
        }

        try (Connection connection = pools.borrow(datasource(db))) {
            assertThat(read(connection, variables)).isEqualTo(driver).first().isEqualTo("utf8mb4");
        }
        assertThat(results(computedTexts(db))).endsWith(report(db.groups())).isEqualTo(results(table(db, "texts")));
        assertThat(chart("BAR", computedTexts(db), "", "").rows()).extracting(List::getFirst).contains("中文", "😀", "😡");
    }

    /**
     * A view keeps the collation of the session that created it, here the driver's, so its computed texts are grouped as
     * before. A constant to compare them with has the one of the database, and neither wins over the other: an error, not
     * another result. MySQL and MariaDB let {@code _bin} win, so there the filter tells upper from lower case.
     */
    @ParameterizedTest
    @MethodSource("utf8mb4Databases")
    void computedTextsOfAViewKeepTheirCollation(Db db) throws SQLException {
        String driver = db.kind() == DatabaseKind.MYSQL ? "utf8mb4_0900_ai_ci" : "utf8mb4_uca1400_ai_ci";
        asSuperuser(db.kind(), List.of("SET NAMES utf8mb4 COLLATE " + driver, "CREATE OR REPLACE VIEW " + db.name()
                + ".v AS SELECT CASE WHEN amount < 4 THEN 'East' ELSE '其他' END AS k, grp, amount FROM " + db.name() + ".texts"));
        long view = table(db, "v");

        assertThat(chart("BAR", view, "", "").rows()).containsExactly(List.of("其他", 252L),
                List.of("East", 3L));
        if (db.collation().equals(driver) || db.collation().equals("utf8mb4_bin")) {
            assertThat(filtered(view, "EQ", "East")).isEqualTo(3);
            assertThat(filtered(view, "EQ", "east")).isEqualTo(db.collation().equals(driver) ? 3 : 0);
        } else {
            ApiException e = catchThrowableOfType(ApiException.class, () -> filtered(view, "EQ", "East"));
            assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
            assertThat(e.details()).hasFieldOrPropertyWithValue("dbCode", "1267");
        }
    }

    // ---- connections -----------------------------------------------------------------------------------------------------

    static List<String> read(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            List<String> values = new ArrayList<>();
            rs.next();
            for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                values.add(rs.getString(i));
            }
            return values;
        }
    }

    /** Three connections at once, so all of them new; and again after a query was rolled back and they were returned. */
    @ParameterizedTest
    @MethodSource("utf8mb4Databases")
    void everyConnectionOfAPoolIsSetUp(Db db) throws SQLException {
        long datasource = datasource(db);
        for (int round = 0; round < 2; round++) {
            List<Connection> connections = new ArrayList<>();
            try {
                for (int i = 0; i < 3; i++) {
                    connections.add(pools.borrow(datasource));
                }
                assertThat(connections.stream().map(this::connectionId).distinct()).hasSize(3);
                for (Connection connection : connections) {
                    assertSetUp(db, connection);
                    ReadOnlySession.withReadOnly(connection, db.kind(), BUDGET, ZoneId.of("UTC"), c -> read(c, "SELECT 1"));
                    assertSetUp(db, connection);
                }
            } finally {
                for (Connection connection : connections) {
                    connection.close();
                }
            }
        }
    }

    String connectionId(Connection connection) {
        try {
            return read(connection, "SELECT CONNECTION_ID()").getFirst();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    static void assertSetUp(Db db, Connection connection) throws SQLException {
        assertThat(read(connection, "SELECT @@character_set_connection, @@collation_connection, COLLATION('a'),"
                + " @@div_precision_increment, @@" + (db.kind() == DatabaseKind.MYSQL ? "transaction_read_only" : "tx_read_only")))
                .containsExactly("utf8mb4", db.collation(), db.collation(), "30", "1");
        assertThat(read(connection, "SELECT @@sql_mode").getFirst()).contains("ONLY_FULL_GROUP_BY", "STRICT_TRANS_TABLES")
                .doesNotContain("ANSI_QUOTES", "NO_BACKSLASH_ESCAPES");
    }

    /** The read-only check compares names in the catalog, with the same session settings. */
    @ParameterizedTest
    @MethodSource("allDatabases")
    void theConnectionTestStillPasses(Db db) {
        ConnectionTestResult result = tester.test(db.reader());

        assertThat(result.success()).as("%s", result.failure()).isTrue();
    }
}
