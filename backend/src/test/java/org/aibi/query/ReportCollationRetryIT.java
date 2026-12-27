package org.aibi.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceAccess;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.SourceMetadata;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.datasource.pool.DatasourcePoolRegistry;
import org.aibi.query.exec.JdbcResultMapper;
import org.aibi.query.exec.QueryExecutor;
import org.aibi.query.plan.AstSqlGenerator;
import org.aibi.query.policy.NoopQueryPolicy;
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
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Texts that a SQL dataset computes without a text column take the collation of the connection. When a report cannot align
 * them with the columns of a table for that reason, it is read with the default collation of the database instead, if that
 * ignores case (架构 §2.6.7, #600). Nothing else is. Each {@link Db} is a database of its own with another default.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
class ReportCollationRetryIT {

    static final long KEY = 1;
    static final long GRP = 2;
    static final long AMOUNT = 3;
    /** Differ in case, a trailing space, an accent, or only as emoji. The amount of row {@code i} is {@code 1 << i}. */
    static final List<String> TEXTS = List.of("East", "EAST", "East ", "中文", "😀", "😡", "é", "e");

    record Db(DatabaseKind kind, String collation) {

        String charset() {
            return collation.substring(0, collation.indexOf('_'));
        }

        boolean utf8mb4() {
            return charset().equals("utf8mb4");
        }

        boolean ignoresCase() {
            return utf8mb4() && collation.endsWith("_ci");
        }

        /** Of the connections. */
        String driverCollation() {
            return kind == DatabaseKind.MYSQL ? "utf8mb4_0900_ai_ci" : "utf8mb4_uca1400_ai_ci";
        }

        /** The default can take the place of the driver's. */
        boolean retried() {
            return ignoresCase() && !collation.equals(driverCollation());
        }

        String name() {
            return "t600_" + collation;
        }

        ConnectionSpec reader() {
            ConnectionSpec sample = PivotSqlIT.reader(kind);
            return new ConnectionSpec(kind, sample.host(), sample.port(), name(), sample.username(), sample.password(),
                    ZoneId.of("UTC"));
        }

        @Override
        public String toString() {
            return kind + " " + collation;
        }
    }

    static final List<Db> DATABASES = Stream.of(DatabaseKind.MYSQL, DatabaseKind.MARIADB).flatMap(kind -> Stream.of(
            kind == DatabaseKind.MYSQL ? "utf8mb4_0900_ai_ci" : "utf8mb4_uca1400_ai_ci", "utf8mb4_general_ci",
            "utf8mb4_unicode_ci", "utf8mb4_bin", kind == DatabaseKind.MYSQL ? "utf8mb4_0900_as_cs" : "utf8mb4_uca1400_as_cs",
            "latin1_swedish_ci").map(collation -> new Db(kind, collation))).toList();

    static Stream<Db> utf8mb4Databases() {
        return DATABASES.stream().filter(Db::utf8mb4);
    }

    static Stream<Db> databasesIgnoringCase() {
        return DATABASES.stream().filter(Db::ignoresCase);
    }

    static Stream<Db> databasesTellingCase() {
        return DATABASES.stream().filter(db -> db.utf8mb4() && !db.ignoresCase());
    }

    static Stream<Db> retriedDatabases() {
        return DATABASES.stream().filter(Db::retried);
    }

    static Stream<Db> otherDatabases() {
        return DATABASES.stream().filter(db -> !db.utf8mb4());
    }

    static Stream<Db> allDatabases() {
        return DATABASES.stream();
    }

    @Autowired
    DatasourceCatalog catalog;

    @Autowired
    DatasourceAccess access;

    @Autowired
    SourceMetadata metadata;

    @Autowired
    DatasourcePoolRegistry pools;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

    final Map<Long, DatasetLookup.Dataset> datasets = new HashMap<>();
    /** New for every test, so with a pool of its own that has one connection as long as they are used one by one. */
    final Map<Db, Long> datasources = new HashMap<>();
    /** Everything sent on the connections that queries borrow. */
    final List<String> sent = new ArrayList<>();
    /** Told each before it is sent; may throw. */
    Sending sending = sql -> { };
    int timeoutSeconds = 30;

    @FunctionalInterface
    interface Sending {
        void before(String sql) throws SQLException;
    }

    // ---- setup ---------------------------------------------------------------------------------------------------------

    @BeforeAll
    static void createDatabases() throws SQLException {
        for (Db db : DATABASES) {
            String name = db.name();
            String opposite = db.collation().equals("utf8mb4_bin") ? "utf8mb4_general_ci" : "utf8mb4_bin";
            // Nothing, so with the default of the database; that of latin1 cannot store the texts.
            String options = db.utf8mb4() ? "" : " CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci";
            List<String> sql = new ArrayList<>(List.of("DROP DATABASE IF EXISTS " + name,
                    "CREATE DATABASE " + name + " CHARACTER SET " + db.charset() + " COLLATE " + db.collation(),
                    "GRANT SELECT ON `" + name.replace("_", "\\_") + "`.* TO 'bi_reader'@'%'",
                    "CREATE TABLE " + name + ".texts (id int, k varchar(20), grp varchar(20), amount int)" + options,
                    "CREATE TABLE " + name + ".link (k varchar(20), grp varchar(20), amount int)" + options,
                    "CREATE TABLE " + name + ".driver (k varchar(20), grp varchar(20), amount int)"
                            + " CHARACTER SET utf8mb4 COLLATE " + db.driverCollation(),
                    "CREATE VIEW " + name + ".slow AS SELECT id, grp, amount FROM " + name + ".texts WHERE SLEEP(0.5) = 0",
                    "CREATE TABLE " + name + ".opposite (k varchar(20), grp varchar(20), amount int)"
                            + " CHARACTER SET utf8mb4 COLLATE " + opposite));
            for (int i = 0; i < TEXTS.size(); i++) {
                sql.add("INSERT INTO " + name + ".texts VALUES (" + i + ", '" + TEXTS.get(i) + "', '" + (i % 2 == 0 ? "x" : "y")
                        + "', " + (1 << i) + ")");
            }
            for (String table : List.of("link", "opposite", "driver")) {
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
    }

    static void asSuperuser(DatabaseKind kind, List<String> statements) throws SQLException {
        PivotQueryIT.asSuperuser(kind, statements.toArray(String[]::new));
    }

    /** As the application's, but listening to its connections. */
    QueryService service() throws SQLException {
        DatasourcePoolRegistry listened = mock(DatasourcePoolRegistry.class);
        when(listened.borrow(anyLong())).thenAnswer(call -> listenedTo(pools.borrow(call.<Long>getArgument(0))));
        return new QueryService(catalog, access, new NoopQueryPolicy(), new AstSqlGenerator(),
                new QueryExecutor(listened, new JdbcResultMapper()), new QueryProperties(timeoutSeconds, 10_000, 1000), metadata,
                id -> Optional.ofNullable(datasets.get(id)));
    }

    Connection listenedTo(Connection connection) {
        return proxy(Connection.class, connection, (method, args) -> {
            if (method.equals("prepareStatement")) {
                sending((String) args[0]);
            }
        });
    }

    void sending(String sql) throws SQLException {
        sent.add(sql);
        sending.before(sql);
    }

    @FunctionalInterface
    interface Call {
        void before(String method, Object[] args) throws SQLException;
    }

    <T> T proxy(Class<T> type, T target, Call call) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (self, method, args) -> {
            call.before(method.getName(), args);
            try {
                Object result = method.invoke(target, args);
                return !method.getName().equals("createStatement") ? result
                        : proxy(Statement.class, (Statement) result, (name, sql) -> {
                            if (name.equals("execute")) {
                                sending((String) sql[0]);
                            }
                        });
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }));
    }

    long datasource(Db db) {
        return datasources.computeIfAbsent(db, d -> {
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

    static final List<DatasetLookup.Field> FIELDS = List.of(PivotQueryIT.field(KEY, "k", DataType.STRING),
            PivotQueryIT.field(GRP, "grp", DataType.STRING), PivotQueryIT.field(AMOUNT, "amount", DataType.INTEGER));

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

    /** Created by a session with the collation that the driver sets. */
    long view(Db db, String select) throws SQLException {
        asSuperuser(db.kind(), List.of("USE " + db.name(), "SET NAMES utf8mb4 COLLATE " + db.driverCollation(),
                "CREATE OR REPLACE VIEW v AS " + select));
        return table(db, "v");
    }

    /** The {@link #TEXTS} as constants, chosen by a number. */
    long computedTexts(Db db) {
        StringBuilder key = new StringBuilder("CASE id");
        for (int i = 0; i < TEXTS.size(); i++) {
            key.append(" WHEN ").append(i).append(" THEN '").append(TEXTS.get(i)).append("'");
        }
        return sql(db, "SELECT " + key + " END AS k, grp, amount FROM texts");
    }

    // ---- requests ----------------------------------------------------------------------------------------------------------

    static final Duration BUDGET = Duration.ofSeconds(30);

    static ReportQuery byKey(long dataset) {
        return new ReportQuery(QueryEntry.REPORT_DATA, dataset, List.of(),
                List.of(new ReportQuery.Group("a1", KEY, null, SortDirection.ASC)),
                List.of(new ReportQuery.Aggregates(List.of("a1"), List.of(new ReportQuery.Measure("b1", AMOUNT,
                        Aggregation.SUM)))), false);
    }

    static QueryContext context() {
        return QueryContext.ofReport(1, Role.EDITOR, QueryEntry.REPORT_DATA, 7L);
    }

    Map<String, ReportRows> link(ReportQuery owner, ReportQuery linked, SourceQuery... notLinked) throws SQLException {
        List<SourceQuery> sources = new ArrayList<>(List.of(new SourceQuery("s0", owner), new SourceQuery("s1", linked)));
        sources.addAll(List.of(notLinked));
        return service().runReport(new ReportSourcesQuery(sources,
                List.of(new Alignment("a1", "s0", List.of("s1"))), new ReportTimeBudget(Duration.ofSeconds(timeoutSeconds))),
                context());
    }

    Map<String, ReportRows> link(long owner, long linked) throws SQLException {
        return link(byKey(owner), byKey(linked));
    }

    /** The sums of a source by the text of the group. */
    static Map<Object, Long> sums(ReportRows source) {
        Map<Object, Long> sums = new HashMap<>();
        source.levels().getFirst().rows().forEach(row -> sums.put(source.groupValues().get("a1")[row.numbers()[0] - 1],
                ((Number) row.values()[0]).longValue()));
        return sums;
    }

    static List<Long> sumsInOrder(ReportRows source) {
        return source.levels().getFirst().rows().stream().map(row -> ((Number) row.values()[0]).longValue()).toList();
    }

    ApiException failure(ReportQuery owner, ReportQuery linked) {
        ApiException e = catchThrowableOfType(ApiException.class, () -> link(owner, linked));
        assertThat(e).isNotNull();
        return e;
    }

    ApiException failure(long owner, long linked) {
        return failure(byKey(owner), byKey(linked));
    }

    void assertMismatch(long owner, long linked) {
        assertMismatch(byKey(owner), byKey(linked));
    }

    void assertMismatch(ReportQuery owner, ReportQuery linked) {
        ApiException e = failure(owner, linked);
        assertThat(e.code()).as(e.getMessage()).isEqualTo(ErrorCode.REPORT_DATA_INVALID);
        assertThat(e.details()).isEqualTo(new ReportKeyDetails(ReportKeyDetails.KEY_COLLATION_MISMATCH, "a1", "s1"));
    }

    // ---- what was sent, and the connection ----------------------------------------------------------------------------------

    static final String ASKS = "SELECT IF(@@character_set_database = 'utf8mb4' AND RIGHT(@@collation_database, 3) = '_ci'"
            + " AND @@collation_database <> @@collation_connection, @@collation_connection, NULL)";
    static final String CHANGES = "SET SESSION collation_connection = @@collation_database";
    static final String RESTORES = "SET SESSION collation_connection = ?";

    /** Of what was sent since the last call, that about the collation of the session. */
    List<String> aboutTheSession() {
        List<String> found = sent.stream().filter(sql -> sql.contains("@@") || sql.contains("collation_")).toList();
        sent.clear();
        return found;
    }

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

    /**
     * What the next user of the datasource gets: the settings that connections have from the start.
     *
     * @return the ID of the connection
     */
    String nextConnection(Db db) throws SQLException {
        try (Connection connection = pools.borrow(datasource(db))) {
            assertThat(read(connection, "SELECT @@character_set_connection, @@collation_connection, @@div_precision_increment"))
                    .containsExactly("utf8mb4", db.driverCollation(), "30");
            assertThat(connection.isReadOnly()).isTrue();
            return read(connection, "SELECT CONNECTION_ID()").getFirst();
        }
    }

    // ---- computed texts --------------------------------------------------------------------------------------------------------

    /** Expressions without a text column, and the groups of {@code link} that their rows belong to. */
    static final Map<String, List<String>> COMPUTED = Map.of(
            "'华东'", List.of("华东"),
            "CASE WHEN amount < 4 THEN '华东' ELSE '其他' END", List.of("华东", "其他"),
            "DATE_FORMAT(CAST('2026-01-15' AS DATE), '%Y-%m')", List.of("2026-01"),
            "CAST(id - id + 1 AS CHAR)", List.of("1"),
            "CONCAT(id - id + 1, '')", List.of("1"));

    long computed(Db db, String expression) {
        return sql(db, "SELECT " + expression + " AS k, grp, amount FROM texts");
    }

    @ParameterizedTest
    @MethodSource("databasesIgnoringCase")
    void computedTextsAreAlignedWithColumnsOfTheDefaultCollation(Db db) throws SQLException {
        long table = table(db, "link");
        String connection = nextConnection(db);
        for (Map.Entry<String, List<String>> each : COMPUTED.entrySet()) {
            String expression = each.getKey();
            List<String> keys = each.getValue();
            long computed = computed(db, expression);

            Map<String, ReportRows> result = link(table, computed);

            assertThat(aboutTheSession()).as(expression)
                    .isEqualTo(db.retried() ? List.of(ASKS, CHANGES, RESTORES) : List.of());
            // Every group of the computed source is one of the table's four, so it gets no number of its own.
            Object[] owned = result.get("s0").groupValues().get("a1");
            assertThat(owned).as(expression).hasSize(4);
            assertThat(owned).as(expression).startsWith(result.get("s1").groupValues().get("a1"));
            assertThat(sums(result.get("s1"))).as(expression).isEqualTo(keys.size() == 1 ? Map.of(keys.getFirst(), 255L)
                    : Map.of(keys.getFirst(), 3L, keys.getLast(), 252L));
            // The other way round, the table's groups that are not computed come after those that are.
            assertThat(link(computed, table).get("s1").groupValues().get("a1")).as(expression).hasSize(4)
                    .startsWith(keys.stream().sorted(Comparator.comparing(k -> List.of((Object[]) owned).indexOf(k))).toArray());
            sent.clear();
        }
        assertThat(nextConnection(db)).isEqualTo(connection);
    }

    /** Neither with the collation of the connection nor with that of the database: as before. */
    @ParameterizedTest
    @MethodSource("utf8mb4Databases")
    void columnsOfAnotherCollationAreStillNotAligned(Db db) throws SQLException {
        String connection = nextConnection(db);
        long opposite = table(db, "opposite");
        assertMismatch(table(db, "link"), opposite);
        for (String expression : COMPUTED.keySet()) {
            aboutTheSession();
            assertMismatch(opposite, computed(db, expression));
            assertThat(aboutTheSession()).isEqualTo(db.retried() ? List.of(ASKS, CHANGES, RESTORES) : List.of(ASKS));
            assertMismatch(computed(db, expression), opposite);
        }
        assertThat(nextConnection(db)).isEqualTo(connection);
    }

    /** {@code latin1} would turn Chinese texts and emoji into question marks. */
    @ParameterizedTest
    @MethodSource("otherDatabases")
    void nothingIsRetriedWhenTheDatabaseIsNotUtf8mb4(Db db) throws SQLException {
        assertMismatch(table(db, "link"), computed(db, "'华东'"));
        assertThat(aboutTheSession()).containsExactly(ASKS);
        nextConnection(db);
    }

    // ---- one set of rules in one snapshot ------------------------------------------------------------------------------------------

    /** The sums of {@link #TEXTS} by the collations that a retry changes to: é = e, East = EAST = "East ", 中文, 😀 = 😡. */
    static final List<Long> GROUPS_OF_THE_DATABASE = List.of(192L, 7L, 8L, 48L);

    /**
     * Groups, filters and the alignment follow the collation of the database for all sources, so the computed texts have the
     * groups that the same texts have in a table.
     */
    @ParameterizedTest
    @MethodSource("retriedDatabases")
    void allSourcesAreReadWithTheSameRules(Db db) throws SQLException {
        long stored = table(db, "texts");

        Map<String, ReportRows> result = link(stored, computedTexts(db));

        assertThat(sumsInOrder(result.get("s0"))).isEqualTo(GROUPS_OF_THE_DATABASE);
        assertThat(sumsInOrder(result.get("s1"))).isEqualTo(GROUPS_OF_THE_DATABASE);
        assertThat(result.get("s1").groupValues().get("a1")).isEqualTo(result.get("s0").groupValues().get("a1"));

        // The texts of a filter are compared by the same rules as well.
        Map<String, ReportRows> filtered = link(byKey(stored), east(computedTexts(db)));
        assertThat(sumsInOrder(filtered.get("s1"))).containsExactly(7L);
        assertThat(sumsInOrder(link(byKey(stored), east(stored)).get("s1"))).isEqualTo(sumsInOrder(filtered.get("s1")));
    }

    static ReportQuery east(long dataset) {
        ReportQuery all = byKey(dataset);
        return new ReportQuery(all.entry(), dataset, List.of(ReportQueryIT.filter(KEY, FilterOperator.EQ, "[\"east\"]")),
                all.groups(), all.levels(), false);
    }

    /**
     * That holds for a source in the same datasource that is not linked to any other as well: its groups and filters are those
     * of a table, not those that the dataset has in a chart or in a report of its own (accepted in #600).
     */
    @ParameterizedTest
    @MethodSource("retriedDatabases")
    void aSourceThatIsNotLinkedFollowsTheSameRules(Db db) throws SQLException {
        long texts = computedTexts(db);
        // The driver's collation of MySQL tells "East " from "East", that of MariaDB does not; neither takes emoji for equal.
        List<Long> alone = db.kind() == DatabaseKind.MYSQL ? List.of(3L, 4L, 192L, 8L, 16L, 32L)
                : List.of(7L, 192L, 8L, 16L, 32L);
        assertThat(sumsInOrder(service().runReport(byKey(texts), context()))).containsExactlyInAnyOrderElementsOf(alone);
        assertThat(sumsInOrder(service().runReport(east(texts), context())))
                .containsExactly(db.kind() == DatabaseKind.MYSQL ? 3L : 7L);

        Map<String, ReportRows> result = link(byKey(table(db, "link")), byKey(computed(db, "'华东'")),
                new SourceQuery("s2", byKey(texts)), new SourceQuery("s3", east(texts)));

        assertThat(aboutTheSession()).containsExactly(ASKS, CHANGES, RESTORES);
        assertThat(sumsInOrder(result.get("s2"))).isEqualTo(GROUPS_OF_THE_DATABASE);
        assertThat(sumsInOrder(result.get("s3"))).containsExactly(7L);
    }

    /** A source without data has no collation, so nothing differs and the groups are those of the dataset alone. */
    @ParameterizedTest
    @MethodSource("retriedDatabases")
    void nothingIsRetriedWhenTheOtherSourceHasNoData(Db db) throws SQLException {
        long texts = computedTexts(db);
        List<Long> alone = sumsInOrder(service().runReport(byKey(texts), context()));

        // No "east" in it.
        assertThat(sumsInOrder(link(byKey(texts), east(table(db, "link"))).get("s0"))).isEqualTo(alone);
        assertThat(aboutTheSession()).isEmpty();

        assertThat(sumsInOrder(link(texts, table(db, "link")).get("s0"))).isEqualTo(GROUPS_OF_THE_DATABASE)
                .hasSizeLessThan(alone.size());
    }

    /** The change of the collation neither ends the transaction nor its snapshot. */
    @ParameterizedTest
    @MethodSource("retriedDatabases")
    void dataThatArrivesAfterTheFirstCheckIsNotSeen(Db db) throws SQLException {
        String late = db.name() + ".link";
        List<String> inserted = new ArrayList<>();
        sending = sql -> {
            if (sql.equals(CHANGES)) {
                asSuperuser(db.kind(), List.of("INSERT INTO " + late + " VALUES ('late', 'x', 1000)"));
                inserted.add(sql);
            }
        };
        try {
            Map<String, ReportRows> result = link(table(db, "link"), computed(db, "'华东'"));

            assertThat(inserted).hasSize(1);
            assertThat(result.get("s0").groupValues().get("a1")).hasSize(4).doesNotContain("late");
            sending = sql -> { };
            assertThat(link(table(db, "link"), computed(db, "'华东'")).get("s0").groupValues().get("a1")).contains("late");
        } finally {
            asSuperuser(db.kind(), List.of("DELETE FROM " + late + " WHERE k = 'late'"));
        }
    }

    /**
     * A view keeps the collation of the session that created it, so with that of the database its constants cannot be compared
     * with those of a filter. The report could not be read before; it is refused for the same reason.
     */
    @ParameterizedTest
    @MethodSource("retriedDatabases")
    void aConflictThatOnlyTheRetryHasIsReportedAsTheMismatch(Db db) throws SQLException {
        long view = view(db, "SELECT CASE WHEN amount < 4 THEN 'East' ELSE '其他' END AS k, grp, amount FROM texts");
        String connection = nextConnection(db);

        ReportQuery owner = byKey(table(db, "link"));

        assertMismatch(owner, east(view));

        assertThat(aboutTheSession()).containsExactly(ASKS, CHANGES, RESTORES);
        assertThat(nextConnection(db)).isEqualTo(connection);
    }

    // ---- databases that tell upper from lower case ---------------------------------------------------------------------------------

    /** As before: with their collation, rows would silently be missing in the two cases below. */
    @ParameterizedTest
    @MethodSource("databasesTellingCase")
    void nothingIsRetriedWhenTheDatabaseTellsCase(Db db) throws SQLException {
        String connection = nextConnection(db);
        long table = table(db, "link");
        for (String expression : COMPUTED.keySet()) {
            assertMismatch(table, computed(db, expression));
            assertThat(aboutTheSession()).as(expression).containsExactly(ASKS);
            assertMismatch(computed(db, expression), table);
            assertThat(aboutTheSession()).as(expression).containsExactly(ASKS);
        }
        assertThat(nextConnection(db)).isEqualTo(connection);
    }

    /** The SQL selects half of its rows only because the connection ignores case. The report has no filter. */
    @ParameterizedTest
    @MethodSource("databasesTellingCase")
    void aDatasetThatComparesConstantsLosesNoRows(Db db) throws SQLException {
        long comparing = sql(db, "SELECT k, grp, amount FROM (SELECT '华东' AS k,"
                + " CASE WHEN amount < 16 THEN 'East' ELSE 'EAST' END AS grp, amount FROM texts) t WHERE grp = 'EAST'");
        assertThat(sums(service().runReport(byKey(comparing), context()))).isEqualTo(Map.of("华东", 255L));

        assertMismatch(table(db, "link"), comparing);

        assertThat(aboutTheSession()).containsExactly(ASKS);
    }

    /**
     * The view keeps the collation of the session that created it, but a {@code _bin} one of the filter's value would win over
     * it. The linked field is a column of a table, so the check would not notice.
     */
    @ParameterizedTest
    @MethodSource("databasesTellingCase")
    void aFilteredConstantOfAViewLosesNoRows(Db db) throws SQLException {
        long view = view(db, "SELECT k, CASE WHEN amount < 4 THEN 'East' ELSE 'EAST' END AS grp, amount FROM link");
        ReportQuery all = byKey(view);
        ReportQuery filtered = new ReportQuery(all.entry(), view,
                List.of(ReportQueryIT.filter(GRP, FilterOperator.EQ, "[\"East\"]")), all.groups(), all.levels(), false);
        assertThat(sums(service().runReport(filtered, context())))
                .isEqualTo(Map.of("华东", 1L, "其他", 2L, "2026-01", 4L, "1", 8L));

        assertMismatch(filtered, byKey(computed(db, "'华东'")));

        assertThat(aboutTheSession()).containsExactly(ASKS);
    }

    // ---- everything else is as before --------------------------------------------------------------------------------------------

    QueryResult chart(String type, long dataset, String series, String filters) throws SQLException {
        return service().run(ChartQuery.data(PivotQueryIT.JSON.readTree("{\"specVersion\": 1, \"chartType\": \"" + type
                + "\", \"datasetId\": " + dataset + ", \"dimensions\": [{\"fieldId\": 1}], " + series
                + "\"measures\": [{\"fieldId\": 3, \"aggregation\": \"SUM\"}], \"filters\": [" + filters + "]}")),
                new QueryContext(1, Role.EDITOR, QueryEntry.CHART_DATA));
    }

    /** Charts, pivot tables, candidate values, reports of one source and those whose texts have the same rules anyway. */
    @ParameterizedTest
    @MethodSource("allDatabases")
    void nothingIsSentAboutTheCollationForAnyOtherQuery(Db db) throws SQLException {
        String connection = nextConnection(db);
        for (long dataset : List.of(table(db, "texts"), computedTexts(db))) {
            chart("BAR", dataset, "", "{\"fieldId\": 1, \"operator\": \"EQ\", \"values\": [\"east\"]}");
            chart("PIVOT", dataset, "\"series\": [{\"fieldId\": 2}], ", "");
            service().listFieldValues(FieldValuesQuery.dataset(dataset, KEY, "EAST"),
                    new QueryContext(1, Role.EDITOR, QueryEntry.FIELD_VALUES));
            service().runReport(byKey(dataset), context());
            link(dataset, dataset);
        }
        // With the driver's collation computed texts and a column have always been aligned.
        link(table(db, "driver"), computed(db, "'华东'"));

        assertThat(sent).hasSizeGreaterThan(20);
        assertThat(aboutTheSession()).isEmpty();
        assertThat(nextConnection(db)).isEqualTo(connection);
    }

    // ---- the connection afterwards -------------------------------------------------------------------------------------------------

    /** Success and refusal are in the tests above. */
    @ParameterizedTest
    @MethodSource("retriedDatabases")
    void theCollationIsRestoredAfterATimeout(Db db) throws SQLException {
        String connection = nextConnection(db);
        // One row, half a second, for each of the two checks; eight for the source itself.
        timeoutSeconds = 3;
        long slow = sql(db, "SELECT CASE WHEN amount < 4 THEN '华东' ELSE '其他' END AS k, grp, amount FROM slow");
        long started = System.nanoTime();

        ApiException e = failure(table(db, "link"), slow);

        assertThat(e.code()).isEqualTo(ErrorCode.QUERY_TIMEOUT);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(6));
        assertThat(aboutTheSession()).containsExactly(ASKS, CHANGES, RESTORES);
        assertThat(nextConnection(db)).isEqualTo(connection);
    }

    @ParameterizedTest
    @MethodSource("retriedDatabases")
    void theCollationIsRestoredAfterAnErrorOfASource(Db db) throws SQLException {
        String connection = nextConnection(db);
        sending = sql -> {
            if (sql.contains("SUM(")) {
                throw new SQLException("broken", "HY000", 1105);
            }
        };

        assertThat(failure(table(db, "link"), computed(db, "'华东'")).code()).isEqualTo(ErrorCode.QUERY_FAILED);

        assertThat(aboutTheSession()).containsExactly(ASKS, CHANGES, RESTORES);
        assertThat(nextConnection(db)).isEqualTo(connection);
    }

    /** The report is complete by then; the pool must not give the connection to anybody. */
    @ParameterizedTest
    @MethodSource("retriedDatabases")
    void aConnectionThatCannotBeRestoredIsDropped(Db db) throws SQLException {
        String connection = nextConnection(db);
        sending = sql -> {
            if (sql.equals(RESTORES)) {
                throw new SQLException("refused", "HY000", 1105);
            }
        };

        assertThat(sums(link(table(db, "link"), computed(db, "'华东'")).get("s1"))).isEqualTo(Map.of("华东", 255L));

        assertThat(nextConnection(db)).isNotEqualTo(connection);
    }
}
