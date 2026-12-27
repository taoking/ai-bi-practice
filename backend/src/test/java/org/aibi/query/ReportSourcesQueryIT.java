package org.aibi.query;

import static org.aibi.query.PivotQueryIT.asSuperuser;
import static org.aibi.query.ReportQueryIT.aggregates;
import static org.aibi.query.ReportQueryIT.detail;
import static org.aibi.query.ReportQueryIT.failures;
import static org.aibi.query.ReportQueryIT.field;
import static org.aibi.query.ReportQueryIT.filter;
import static org.aibi.query.ReportQueryIT.group;
import static org.aibi.query.ReportQueryIT.lines;
import static org.aibi.query.ReportQueryIT.measure;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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
import org.aibi.datasource.pool.DatasourcePoolRegistry;
import org.aibi.query.exec.JdbcResultMapper;
import org.aibi.query.exec.QueryExecutor;
import org.aibi.query.exec.QueryFailedDetails;
import org.aibi.query.exec.QueryTimeoutDetails;
import org.aibi.query.exec.ResultMapper;
import org.aibi.query.plan.AstSqlGenerator;
import org.aibi.query.policy.NoopQueryPolicy;
import org.aibi.query.policy.QueryPolicy;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.request.ReportSourcesQuery;
import org.aibi.query.request.ReportSourcesQuery.Alignment;
import org.aibi.query.request.ReportSourcesQuery.SourceQuery;
import org.aibi.query.request.ReportTimeBudget;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.QueryRowsLimitDetails;
import org.aibi.query.result.ReportKeyDetails;
import org.aibi.query.result.ReportRows;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.result.ValueNotUniqueDetails;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.sql.SqlGenerator;
import org.aibi.query.sql.render.RenderedSql;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.EnumSource.Mode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Several sources of one report through {@link QueryService#runReport(ReportSourcesQuery, QueryContext)} on PostgreSQL, MySQL
 * and MariaDB (CR-008 §5.4, 架构 §2.6.7). What one source does is in {@link ReportQueryIT}.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class ReportSourcesQueryIT {

    /** Fields of {@link #table}. */
    static final long KEY = 1;
    static final long CHANNEL = 2;
    static final long DAY = 3;
    static final long AMOUNT = 4;
    static final long FLAG = 5;
    static final long RATIO = 6;

    /** The group that is linked; X in the design. */
    static final String X = "a3";
    static final String C2 = "c2";
    static final SortDirection ASC = SortDirection.ASC;
    static final SortDirection DESC = SortDirection.DESC;

    static final Map<DatabaseKind, Long> DATASOURCES = new EnumMap<>(DatabaseKind.class);
    /** So that every test has tables of its own. */
    static int tables;
    static final Map<DatabaseKind, List<String>> CREATED = new EnumMap<>(DatabaseKind.class);

    @Autowired
    DatasourceCatalog catalog;

    @Autowired
    DatasourceAccess access;

    @Autowired
    DatasourcePoolRegistry pools;

    @Autowired
    SourceMetadata metadata;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

    // ---- setup -------------------------------------------------------------------------------------------------------

    @BeforeAll
    static void typesAndCollations() throws SQLException {
        asSuperuser(DatabaseKind.POSTGRESQL, "CREATE EXTENSION IF NOT EXISTS citext SCHEMA public",
                "CREATE DOMAIN sample.ci589 AS public.citext", "CREATE DOMAIN sample.ci589b AS sample.ci589",
                "CREATE DOMAIN sample.text589 AS text",
                "CREATE COLLATION sample.nd589 (provider = icu, locale = 'und-u-ks-level2', deterministic = false)",
                "CREATE COLLATION sample.nd589b (provider = icu, locale = 'de-u-ks-level2', deterministic = false)",
                "CREATE DOMAIN sample.nd589d AS text COLLATE sample.nd589");
    }

    @AfterAll
    static void dropAll() throws SQLException {
        for (Map.Entry<DatabaseKind, List<String>> created : CREATED.entrySet()) {
            for (String table : created.getValue()) {
                asSuperuser(created.getKey(), "DROP TABLE IF EXISTS sample." + table);
            }
        }
        asSuperuser(DatabaseKind.POSTGRESQL, "DROP DOMAIN sample.nd589d", "DROP COLLATION sample.nd589",
                "DROP COLLATION sample.nd589b", "DROP DOMAIN sample.text589", "DROP DOMAIN sample.ci589b",
                "DROP DOMAIN sample.ci589", "DROP EXTENSION citext");
        CREATED.clear();
    }

    @BeforeEach
    void datasources() {
        if (DATASOURCES.isEmpty()) {
            for (DatabaseKind kind : DatabaseKind.values()) {
                DATASOURCES.put(kind, save(kind));
            }
        }
    }

    /** A new datasource, so with a new pool. */
    long save(DatabaseKind kind) {
        var spec = PivotSqlIT.reader(kind);
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), now(), now())
                RETURNING id""")
                .params("t589-" + kind + "-" + System.nanoTime(), kind.name(), spec.host(), spec.port(), spec.database(),
                        spec.username(), cipher.encrypt(spec.password()), TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    /** A row of {@link #table}; {@code null} for the default type of the database. */
    static Object[] row(String key, Object amount) {
        return new Object[] {key, null, null, amount, null, null};
    }

    static Object[] row(String key, String channel, String day, Object amount) {
        return new Object[] {key, channel, day, amount, null, null};
    }

    /** What the tests vary; everything else is the application's. */
    class Setup {
        final DatabaseKind kind;
        final long datasource;
        final Map<Long, DatasetLookup.Dataset> datasets = new HashMap<>();
        int timeoutSeconds = 30;
        int maxRows = 10_000;
        Role role = Role.EDITOR;
        SqlGenerator generator = new AstSqlGenerator();
        ResultMapper mapper = new JdbcResultMapper();
        DatasourcePoolRegistry registry = pools;
        final QueryPolicy policy = spy(new NoopQueryPolicy());

        Setup(DatabaseKind kind) {
            this.kind = kind;
            this.datasource = DATASOURCES.get(kind);
        }

        /** A dataset on a new table whose key is a {@code keyType}: key, channel, day, amount, flag, ratio. */
        long table(String keyType, Object[]... rows) throws SQLException {
            String name = "t589_" + ++tables;
            CREATED.computeIfAbsent(kind, k -> new ArrayList<>()).add(name);
            asSuperuser(kind, "CREATE TABLE sample." + name + " (k " + keyType + ", channel varchar(20), day date, amount int,"
                    + " flag boolean, ratio double precision)");
            if (kind == DatabaseKind.POSTGRESQL) {
                asSuperuser(kind, "GRANT SELECT ON sample." + name + " TO " + SamplePg.READER);
            }
            for (Object[] row : rows) {
                asSuperuser(kind, "INSERT INTO sample." + name + " VALUES (" + PivotSqlIT.text((String) row[0]) + ", "
                        + PivotSqlIT.text((String) row[1]) + ", " + PivotSqlIT.text((String) row[2]) + ", " + row[3] + ", "
                        + row[4] + ", " + row[5] + ")");
            }
            long id = datasets.size() + 1;
            datasets.put(id, new DatasetLookup.Dataset(id, datasource, DatasetKind.TABLE, "sample", name, null, FIELDS));
            return id;
        }

        /** With the default type of the database. */
        long table(Object[]... rows) throws SQLException {
            return table("varchar(40)", rows);
        }

        /** Quoted, or the parser of the guard takes it for a keyword. */
        String schema() {
            return kind == DatabaseKind.POSTGRESQL ? "\"sample\"" : "`sample`";
        }

        String nameOf(long dataset) {
            return "sample." + datasets.get(dataset).table();
        }

        /** The same rows as those of {@code dataset}, as a SQL dataset. */
        long sqlOf(long dataset) {
            long id = datasets.size() + 1;
            datasets.put(id, new DatasetLookup.Dataset(id, datasource, DatasetKind.SQL, null, null,
                    "SELECT k, channel, day, amount, flag, ratio FROM " + schema() + "." + datasets.get(dataset).table(), FIELDS));
            return id;
        }

        QueryService service() {
            return new QueryService(catalog, access, policy, generator, new QueryExecutor(registry, mapper),
                    new QueryProperties(timeoutSeconds, maxRows, 1000), metadata, id -> Optional.ofNullable(datasets.get(id)));
        }

        Map<String, ReportRows> run(List<Alignment> alignments, ReportQuery... queries) {
            return run(new ReportTimeBudget(Duration.ofSeconds(timeoutSeconds)), alignments, queries);
        }

        /** The sources are {@code s0}, {@code s1}, ... */
        Map<String, ReportRows> run(ReportTimeBudget budget, List<Alignment> alignments, ReportQuery... queries) {
            List<SourceQuery> sources = new ArrayList<>();
            for (ReportQuery query : queries) {
                sources.add(new SourceQuery("s" + sources.size(), query));
            }
            return service().runReport(new ReportSourcesQuery(sources, alignments, budget),
                    QueryContext.ofReport(1, role, QueryEntry.REPORT_DATA, 7L));
        }

        ApiException failure(List<Alignment> alignments, ReportQuery... queries) {
            ApiException e = catchThrowableOfType(ApiException.class, () -> run(alignments, queries));
            assertThat(e).as("expected an ApiException").isNotNull();
            return e;
        }
    }

    static final List<DatasetLookup.Field> FIELDS = List.of(field(KEY, "k", DataType.STRING),
            field(CHANNEL, "channel", DataType.STRING), field(DAY, "day", DataType.DATE),
            field(AMOUNT, "amount", DataType.INTEGER), field(FLAG, "flag", DataType.BOOLEAN),
            field(RATIO, "ratio", DataType.DECIMAL));

    // ---- requests and results ------------------------------------------------------------------------------------------

    static ReportQuery query(long dataset, List<ReportQuery.Group> groups, ReportQuery.Level... levels) {
        return ReportQueryIT.report(dataset, List.of(), groups, levels);
    }

    static final ReportQuery.Measure SUM = measure(AMOUNT, Aggregation.SUM);

    /** Sums by {@link #KEY}, as the group {@link #X}. */
    static ReportQuery byKey(long dataset, SortDirection direction) {
        return query(dataset, List.of(group(X, KEY, null, direction)), aggregates(List.of(X), SUM));
    }

    static ReportQuery byKey(long dataset) {
        return byKey(dataset, ASC);
    }

    /** The first source has the group. */
    static List<Alignment> aligned(String groupKey, String... linked) {
        return List.of(new Alignment(groupKey, "s0", List.of(linked)));
    }

    /** What the report shows for each group of the owner, then what has no place in it: {@code value=sum of s1}. */
    static List<String> joined(Map<String, ReportRows> result) {
        return joined(result, "s1");
    }

    static List<String> joined(Map<String, ReportRows> result, String linked) {
        ReportRows rows = result.get(linked);
        Map<Integer, Object> sums = new HashMap<>();
        rows.levels().getFirst().rows().forEach(row -> sums.put(row.numbers()[0], row.values()[0]));
        Object[] owner = result.get("s0").groupValues().get(X);
        Object[] own = rows.groupValues().get(X);
        assertThat(Arrays.copyOf(own, owner.length)).isEqualTo(owner);
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < own.length; i++) {
            lines.add((i < owner.length ? "" : "+") + own[i] + "=" + sums.get(i + 1));
        }
        return lines;
    }

    static void assertDataInvalid(ApiException e, String reason, String cellId, String sourceKey) {
        assertThat(e.code()).as(e.getMessage()).isEqualTo(ErrorCode.REPORT_DATA_INVALID);
        assertThat(e.details()).isEqualTo(new ReportKeyDetails(reason, cellId, sourceKey));
    }

    static List<String> executions(CapturedOutput output) {
        return output.getAll().lines().filter(l -> l.contains("query.executed")).toList();
    }

    // ---- T3 of CR-008: the regions with the sales of this month and the last --------------------------------------------

    static final long REGION_NAME = 21;
    static final long MANAGER = 22;
    static final long REGION = 31;
    static final long ORDER_DATE = 32;
    static final long ORDER_AMOUNT = 33;

    static String sales(DatabaseKind kind, String from, String to, String region) throws SQLException {
        String sql = "SELECT SUM(amount) FROM sample.sales_orders WHERE order_date BETWEEN '" + from + "' AND '" + to + "'"
                + (region == null ? "" : " AND region = '" + region + "'");
        try (Connection c = PivotQueryIT.superuser(kind); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return plain(rs.getBigDecimal(1));
        }
    }

    static String plain(Object amount) {
        return amount == null ? null : ((BigDecimal) amount).stripTrailingZeros().toPlainString();
    }

    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void t3ShowsThisMonthAndTheLastForEachRegion(DatabaseKind kind, CapturedOutput output) throws SQLException {
        Setup setup = new Setup(kind);
        setup.datasets.put(1L, new DatasetLookup.Dataset(1, setup.datasource, DatasetKind.TABLE, "sample", "regions", null,
                List.of(field(REGION_NAME, "region_name", DataType.STRING), field(MANAGER, "manager", DataType.STRING))));
        List<DatasetLookup.Field> orders = List.of(field(REGION, "region", DataType.STRING),
                field(ORDER_DATE, "order_date", DataType.DATE), field(ORDER_AMOUNT, "amount", DataType.DECIMAL));
        setup.datasets.put(2L, new DatasetLookup.Dataset(2, setup.datasource, DatasetKind.TABLE, "sample", "sales_orders",
                null, orders));
        setup.datasets.put(3L, new DatasetLookup.Dataset(3, setup.datasource, DatasetKind.SQL, null, null,
                "SELECT region, order_date, amount FROM " + setup.schema() + ".sales_orders", orders));
        ReportQuery.Measure sum = measure(ORDER_AMOUNT, Aggregation.SUM);
        ReportQuery.Level[] levels = {aggregates(List.of(X), sum), aggregates(List.of(), sum)};
        List<ReportQuery.Group> byRegion = List.of(group(X, REGION, null, ASC));

        Map<String, ReportRows> result = setup.run(aligned(X, "s1", "s2"),
                query(1, List.of(group(X, REGION_NAME, null, ASC)), aggregates(List.of(X)),
                        ReportQueryIT.unique(List.of(X), MANAGER)),
                ReportQueryIT.report(2, List.of(filter(ORDER_DATE, FilterOperator.BETWEEN,
                        "[\"2026-06-01\", \"2026-06-30\"]")), byRegion, levels),
                ReportQueryIT.report(3, List.of(filter(ORDER_DATE, FilterOperator.BETWEEN,
                        "[\"2026-05-01\", \"2026-05-31\"]")), byRegion, levels));

        assertThat(result.keySet()).containsExactly("s0", "s1", "s2");
        Object[] regions = result.get("s0").groupValues().get(X);
        assertThat(regions).contains("华东", "华北", "华南", "华中", "西部");
        List<List<String>> months = List.of(List.of("s1", "2026-06-01", "2026-06-30"),
                List.of("s2", "2026-05-01", "2026-05-31"));
        for (List<String> month : months) {
            ReportRows rows = result.get(month.get(0));
            Map<String, String> actual = new HashMap<>();
            for (ReportRows.Row row : rows.levels().get(0).rows()) {
                actual.put((String) rows.groupValues().get(X)[row.numbers()[0] - 1], plain(row.values()[0]));
            }
            assertThat(actual).isNotEmpty();
            for (Object region : regions) {
                assertThat(actual.get(region)).as(region + " " + month)
                        .isEqualTo(sales(kind, month.get(1), month.get(2), (String) region));
            }
            assertThat(plain(rows.levels().get(1).rows().getFirst().values()[0]))
                    .isEqualTo(sales(kind, month.get(1), month.get(2), null));
        }
        verify(setup.policy, times(3)).apply(any(), any());
        // The rules, 2 levels each, and the alignment, which count for the owner; one line per source.
        List<String> lines = executions(output);
        assertThat(lines).hasSize(3).allMatch(l -> l.contains(" reportId=7"));
        assertThat(lines.get(0)).contains("sourceKind=TABLE datasetId=1 ", " statementCount=4 ");
        assertThat(lines.get(1)).contains("sourceKind=TABLE datasetId=2 ", " statementCount=2 ");
        assertThat(lines.get(2)).contains("sourceKind=SQL datasetId=3 ", " statementCount=2 ");
        assertThat(output.getAll()).doesNotContain("华东");
    }

    // ---- which groups are equal ------------------------------------------------------------------------------------------

    /** The example of CR-008 §5.4: the table says EaSt, the sources East and east. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void mixedCaseIsOneGroupWhereTheDatabaseSaysSo(DatabaseKind kind) throws SQLException {
        Setup setup = new Setup(kind);
        long owner = setup.table(row("EaSt", 1), row("West", 1));
        long thisMonth = setup.table(row("East", 150), row("west", 8));
        long lastMonth = setup.table(row("east", 60), row("EAST", 40));

        Map<String, ReportRows> result = setup.run(aligned(X, "s1", "s2"), byKey(owner), byKey(thisMonth), byKey(lastMonth));

        if (kind == DatabaseKind.POSTGRESQL) {
            assertThat(joined(result)).containsExactlyInAnyOrder("EaSt=null", "West=null", "+East=150", "+west=8");
            assertThat(joined(result, "s2")).containsExactlyInAnyOrder("EaSt=null", "West=null", "+east=60", "+EAST=40");
        } else {
            assertThat(joined(result)).containsExactly("EaSt=150", "West=8");
            assertThat(joined(result, "s2")).containsExactly("EaSt=100", "West=null");
        }
    }

    /** Null equals null, but neither an empty text; a trailing space counts where the collation says so. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void nullsEmptyTextsAndTrailingSpaces(DatabaseKind kind) throws SQLException {
        Setup setup = new Setup(kind);
        long owner = setup.table(row(null, 1), row("", 1), row("ab", 1));
        long linked = setup.table(row("ab ", 4), row("", 16), row(null, 32), row(null, 64));

        List<String> joined = joined(setup.run(aligned(X, "s1"), byKey(owner), byKey(linked)));

        // MariaDB pads its default collation, MySQL and PostgreSQL do not.
        assertThat(joined).isEqualTo(kind == DatabaseKind.MARIADB ? List.of("=16", "ab=4", "null=96")
                : List.of("=16", "ab=null", "null=96", "+ab =4"));

        long noNull = setup.table(row("", 1));
        assertThat(joined(setup.run(aligned(X, "s1"), byKey(noNull), byKey(linked)))).contains("=16", "+null=96")
                .last().isEqualTo("+null=96");
        long onlyNull = setup.table(row(null, 1));
        assertThat(joined(setup.run(aligned(X, "s1"), byKey(onlyNull), byKey(linked)))).startsWith("null=96", "+=16");
    }

    /** What the owner does not have comes after its groups, in the order of the group and with nulls last. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void groupsWithoutAMatchComeAfterThoseOfTheOwner(DatabaseKind kind) throws SQLException {
        Setup setup = new Setup(kind);
        long owner = setup.table(row("b", 1), row("d", 1), row("f", 1));
        long linked = setup.table(row("a", 10), row("b", 20), row("c", 30), row("f", 40), row("g", 50), row(null, 60));

        assertThat(joined(setup.run(aligned(X, "s1"), byKey(owner, DESC), byKey(linked, DESC))))
                .containsExactly("f=40", "d=null", "b=20", "+g=50", "+c=30", "+a=10", "+null=60");
        assertThat(joined(setup.run(aligned(X, "s1"), byKey(owner), byKey(linked))))
                .containsExactly("b=20", "d=null", "f=40", "+a=10", "+c=30", "+g=50", "+null=60");
        // The owner need not come first.
        Map<String, ReportRows> reversed = setup.run(List.of(new Alignment(X, "s1", List.of("s0"))), byKey(linked),
                byKey(owner));
        assertThat(reversed.get("s0").groupValues().get(X)).containsExactly("b", "d", "f", "a", "c", "g", null);
        assertThat(lines(reversed.get("s0"), 0)).containsExactly("[1] [20]", "[3] [40]", "[4] [10]", "[5] [30]", "[6] [50]",
                "[7] [60]");
        assertThat(lines(reversed.get("s1"), 0)).containsExactly("[1] [1]", "[2] [1]", "[3] [1]");
    }

    /** Not texts: by value, in one datasource too. No statement asks the database. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void monthsNumbersAndBooleansAreAlignedByValue(DatabaseKind kind, CapturedOutput output) throws SQLException {
        Setup setup = new Setup(kind);
        long owner = setup.table(new Object[] {"o", null, "2026-06-01", 7, true, 0.5},
                new Object[] {"o", null, "2026-05-31", 9, null, 2});
        long linked = setup.table(new Object[] {"l", null, "2026-06-30", 9, false, 2.0},
                new Object[] {"l", null, "2026-04-01", 8, true, 0.25}, new Object[] {"l", null, null, null, true, null});
        ReportQuery.Measure count = measure(KEY, Aggregation.COUNT);
        Map<ReportQuery.Group, List<String>> expected = new LinkedHashMap<>();
        expected.put(group(X, DAY, TimeGrain.MONTH, DESC),
                List.of("2026-06-01=1", "2026-05-01=null", "+2026-04-01=1", "+null=1"));
        expected.put(group(X, AMOUNT, null, ASC), List.of("7=null", "9=1", "+8=1", "+null=1"));
        expected.put(group(X, FLAG, null, ASC), List.of("true=2", "null=null", "+false=1"));
        expected.put(group(X, RATIO, null, ASC), List.of("0.5=null", "2=1", "+0.25=1", "+null=1"));

        expected.forEach((group, joined) -> {
            Map<String, ReportRows> result = setup.run(aligned(X, "s1"), query(owner, List.of(group), aggregates(List.of(X), count)),
                    query(linked, List.of(group), aggregates(List.of(X), count)));
            assertThat(joined(result).stream().map(l -> l.replaceFirst("\\.0=", "=")).toList()).as(group.toString())
                    .isEqualTo(joined);
        });
        assertThat(executions(output)).hasSize(8).allMatch(l -> l.contains(" statementCount=1 "));
    }

    // ---- the levels --------------------------------------------------------------------------------------------------------

    /**
     * A cross table whose sources order the columns differently. On one level the channel is the second group, on the other the
     * first; its numbers must not end up at the key.
     */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void aGroupIsAlignedWhereverItIsOnALevel(DatabaseKind kind) throws SQLException {
        Setup setup = new Setup(kind);
        long owner = setup.table(row("n", "web", null, 1), row("s", "mail", null, 2), row("s", "shop", null, 3));
        long linked = setup.table(row("n", "web", null, 10), row("n", "fax", null, 20), row("s", "shop", null, 40),
                row("w", "web", null, 80));
        List<ReportQuery.Group> groups = List.of(group(X, KEY, null, DESC), group(C2, CHANNEL, null, ASC));
        ReportQuery.Level[] levels = {aggregates(List.of(X, C2), SUM), aggregates(List.of(C2), SUM),
                aggregates(List.of(X), SUM), detail(List.of(C2, X), List.of(AMOUNT), AMOUNT)};

        ReportRows before = setup.run(List.of(), query(linked, groups, levels)).get("s0");
        assertThat(before.groupValues().get(X)).containsExactly("w", "s", "n");
        assertThat(before.groupValues().get(C2)).containsExactly("fax", "shop", "web");

        // mail, shop, web; then fax. The keys stay.
        ReportRows columns = setup.run(aligned(C2, "s1"), query(owner, groups, levels), query(linked, groups, levels)).get("s1");
        assertThat(columns.groupValues().get(C2)).containsExactly("mail", "shop", "web", "fax");
        assertThat(columns.groupValues().get(X)).containsExactly("w", "s", "n");
        assertThat(lines(columns, 0)).containsExactly("[1, 3] [80]", "[2, 2] [40]", "[3, 3] [10]", "[3, 4] [20]");
        assertThat(lines(columns, 1)).containsExactly("[2] [40]", "[3] [90]", "[4] [20]");
        assertThat(lines(columns, 2)).containsExactly("[1] [80]", "[2] [40]", "[3] [30]");
        assertThat(lines(columns, 3)).containsExactly("[2, 2] [40]", "[3, 1] [80]", "[3, 3] [10]", "[4, 3] [20]");

        // By value the same, and then the keys: s, n; then w.
        ReportRows byValue = before.alignedByValue(C2, new Object[] {"mail", "shop", "web"}, "s1");
        ReportRows both = setup.run(List.of(new Alignment(C2, "s0", List.of("s1")), new Alignment(X, "s0", List.of("s1"))),
                query(owner, groups, levels), query(linked, groups, levels)).get("s1");
        ReportRows bothByValue = byValue.alignedByValue(X, new Object[] {"s", "n"}, "s1");
        for (int level = 0; level < levels.length; level++) {
            assertThat(lines(byValue, level)).isEqualTo(lines(columns, level));
            assertThat(lines(bothByValue, level)).isEqualTo(lines(both, level));
        }
        assertThat(lines(both, 0)).containsExactly("[1, 2] [40]", "[2, 3] [10]", "[2, 4] [20]", "[3, 3] [80]");
        assertThat(both.groupValues().get(X)).containsExactly("s", "n", "w");
    }

    /** What is not unique is one row with a mark, wherever its group ends up. A level that is to fail still does. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void aValueThatIsNotUniqueIsMarkedInALinkedSource(DatabaseKind kind) throws SQLException {
        Setup setup = new Setup(kind);
        long owner = setup.table(row("b", 1), row("a", 1));
        long linked = setup.table(row("a", "x", null, 1), row("a", "y", null, 1), row("a", null, null, 1),
                row("b", "z", null, 1), row("b", "z", null, 2), row("c", "p", null, 1), row("c", "q", null, 1),
                row("d", null, null, 1));
        List<ReportQuery.Group> groups = List.of(group(X, KEY, null, DESC));
        ReportQuery marked = query(linked, groups, new ReportQuery.UniqueValue(List.of(X), "v", CHANNEL, true),
                aggregates(List.of(X), SUM));

        ReportRows rows = setup.run(aligned(X, "s1"), byKey(owner, DESC), marked).get("s1");

        assertThat(rows.groupValues().get(X)).containsExactly("b", "a", "d", "c");
        assertThat(lines(rows, 0)).containsExactly("[1] [z]", "[2] []", "[3] [null]", "[4] []");
        assertThat(rows.levels().get(0).rows()).extracting(ReportRows.Row::notUnique).containsExactly(false, true, false, true);

        // 6 different values: too many, whether the one that is not unique is among those read or not.
        setup.maxRows = 5;
        ApiException tooMany = setup.failure(aligned(X, "s1"), byKey(owner, DESC), marked);
        assertThat(tooMany.code()).isEqualTo(ErrorCode.REPORT_TOO_LARGE);
        assertThat(tooMany.details()).isEqualTo(new QueryRowsLimitDetails("QUERY_ROWS", 5, "s1"));
        ApiException notUnique = setup.failure(List.of(), byKey(owner), query(linked, groups,
                new ReportQuery.UniqueValue(List.of(X), "v", CHANNEL)));
        assertThat(notUnique.details()).isEqualTo(new ValueNotUniqueDetails("v"));
    }

    // ---- different rules: MySQL and MariaDB ----------------------------------------------------------------------------------

    static final String BIN = "varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin";

    @ParameterizedTest
    @EnumSource(value = DatabaseKind.class, mode = Mode.EXCLUDE, names = "POSTGRESQL")
    void columnsWithDifferentCollationsAreNotCompared(DatabaseKind kind, CapturedOutput output) throws SQLException {
        Setup setup = new Setup(kind);
        long owner = setup.table(row("East", 1));
        long same = setup.table(row("east", 2));
        long bin = setup.table(BIN, row("east", 4), row("EAST", 8));

        // Without the check: no error, and nothing for East.
        assertDataInvalid(setup.failure(aligned(X, "s1", "s2"), byKey(owner), byKey(same), byKey(setup.sqlOf(bin))),
                ReportKeyDetails.KEY_COLLATION_MISMATCH, X, "s2");
        // The sample database of MariaDB has another default than the connections, so there it is checked once more (#600).
        assertThat(failures(output)).singleElement().asString().contains("datasetId=" + owner + " ",
                "error=REPORT_DATA_INVALID", "statementIndex=" + (kind == DatabaseKind.MARIADB ? 2 : 1) + " reportId=7");
        assertThat(executions(output)).isEmpty();
        assertDataInvalid(setup.failure(aligned(X, "s1"), byKey(bin), byKey(owner)),
                ReportKeyDetails.KEY_COLLATION_MISMATCH, X, "s1");
        // Every alignment is checked, not just the first; the channels have the same collation.
        List<ReportQuery.Group> groups = List.of(group(C2, CHANNEL, null, ASC), group(X, KEY, null, ASC));
        assertDataInvalid(setup.failure(List.of(new Alignment(C2, "s0", List.of("s1")), new Alignment(X, "s0", List.of("s1"))),
                query(owner, groups, aggregates(List.of(C2, X))), query(bin, groups, aggregates(List.of(C2, X)))),
                ReportKeyDetails.KEY_COLLATION_MISMATCH, X, "s1");
        assertThat(joined(setup.run(aligned(X, "s1"), byKey(bin), byKey(setup.sqlOf(bin))))).containsExactlyInAnyOrder(
                "east=4", "EAST=8");
    }

    /** Then there is nothing to compare. Its collation must not be used for the others either. */
    @ParameterizedTest
    @EnumSource(value = DatabaseKind.class, mode = Mode.EXCLUDE, names = "POSTGRESQL")
    void aColumnWithoutDataMayHaveAnyCollation(DatabaseKind kind) throws SQLException {
        Setup setup = new Setup(kind);
        long owner = setup.table(row("East", 1));
        long linked = setup.table(row("east", 2), row("EAST", 4));
        long bin = setup.table(BIN, row("x", 8));
        ReportQuery noneOfBin = ReportQueryIT.report(bin, List.of(filter(AMOUNT, FilterOperator.LT, "[0]")),
                List.of(group(X, KEY, null, ASC)), aggregates(List.of(X), SUM));

        Map<String, ReportRows> result = setup.run(aligned(X, "s1", "s2"), byKey(owner), noneOfBin, byKey(linked));

        assertThat(joined(result, "s1")).containsExactly("East=null");
        assertThat(joined(result, "s2")).containsExactly("East=6");
        assertThat(joined(setup.run(aligned(X, "s1"), noneOfBin, byKey(linked)))).containsExactly("+east=6");
        assertThat(joined(setup.run(aligned(X, "s1"), noneOfBin, noneOfBin))).isEmpty();
        // The owner has no data, the linked sources do not agree.
        long empty = setup.table();
        assertDataInvalid(setup.failure(aligned(X, "s1", "s2"), byKey(empty), byKey(linked), byKey(bin)),
                ReportKeyDetails.KEY_COLLATION_MISMATCH, X, "s2");
    }

    // ---- different rules: PostgreSQL ------------------------------------------------------------------------------------------

    static final String CITEXT = "public.citext";
    static final String TEXT = "text";
    static final String ND = "text COLLATE sample.nd589";

    /** The left type is the owner's. With data and without: PostgreSQL knows the types anyway. */
    @Test
    void postgresTypesWithDifferentRulesAreNotCompared() throws SQLException {
        Setup setup = new Setup(DatabaseKind.POSTGRESQL);
        for (List<String> types : List.of(List.of(TEXT, CITEXT), List.of(CITEXT, TEXT), List.of(CITEXT, "varchar(40)"),
                List.of(CITEXT, "char(6)"), List.of("name", CITEXT), List.of(TEXT, "sample.ci589b"),
                List.of(TEXT, ND), List.of(ND, TEXT), List.of("varchar(40)", "sample.nd589d"),
                List.of(ND, "text COLLATE sample.nd589b"), List.of(ND, "text COLLATE \"C\""), List.of("name", ND))) {
            long owner = setup.table(types.get(0), row("east", 1));
            long linked = setup.table(types.get(1), row("west", 2));
            long empty = setup.table(types.get(1));
            for (long other : List.of(linked, empty, setup.sqlOf(linked))) {
                ApiException e = setup.failure(aligned(X, "s1"), byKey(owner), byKey(other));
                assertThat(e.details()).as(types.toString()).isEqualTo(
                        new ReportKeyDetails(ReportKeyDetails.KEY_COLLATION_MISMATCH, X, "s1"));
            }
        }
        // The first one that differs, not the first.
        long text = setup.table(TEXT, row("east", 1));
        long citext = setup.table(CITEXT, row("east", 1));
        assertDataInvalid(setup.failure(aligned(X, "s1", "s2"), byKey(text), byKey(text), byKey(citext)),
                ReportKeyDetails.KEY_COLLATION_MISMATCH, X, "s2");
    }

    /** Not told by the rules, but the database does not know which one to use. Too strict, as both compare exactly. */
    @Test
    void postgresCollationsThatConflictAreNotCompared(CapturedOutput output) throws SQLException {
        Setup setup = new Setup(DatabaseKind.POSTGRESQL);
        String icu = "text COLLATE pg_catalog.\"en-x-icu\"";
        for (List<String> types : List.of(List.of("text COLLATE \"C\"", icu), List.of(icu, "text COLLATE \"C\""),
                List.of("name", icu), List.of(icu, "name"))) {
            long owner = setup.table(types.get(0), row("secret589", 1));
            long linked = setup.table(types.get(1), row("secret589", 2));
            for (Role role : List.of(Role.ADMIN, Role.VIEWER)) {
                setup.role = role;
                assertDataInvalid(setup.failure(aligned(X, "s1"), byKey(owner), byKey(linked)),
                        ReportKeyDetails.KEY_COLLATION_MISMATCH, X, "s1");
            }
            // With a third source its collation may decide for all. That is no worse: it compares exactly too.
            long third = setup.table(types.get(1), row("secret589", 4), row("SECRET589", 8));
            Map<String, ReportRows> three = setup.run(aligned(X, "s1", "s2"), byKey(owner), byKey(linked), byKey(third));
            assertThat(joined(three)).containsExactly("secret589=2");
            assertThat(joined(three, "s2")).containsExactly("secret589=4", "+SECRET589=8");
        }
        // The rules, the level of the owner, the alignment; the linked source was read, and so were all three.
        assertThat(failures(output)).hasSize(8).allMatch(l -> l.contains("sqlState=42P22")
                && l.contains("statementIndex=3 reportId=7"));
        assertThat(executions(output)).hasSize(8 + 4 * 3);
        assertThat(output.getAll()).doesNotContain("secret589");
    }

    @Test
    void postgresTypesWithTheSameRuleAreCompared() throws SQLException {
        Setup setup = new Setup(DatabaseKind.POSTGRESQL);
        // Both ignore case.
        for (List<String> types : List.of(List.of(CITEXT, CITEXT), List.of(CITEXT, "sample.ci589"),
                List.of("sample.ci589b", CITEXT), List.of("sample.ci589b", "sample.ci589b"), List.of(ND, ND),
                List.of(ND, "varchar(40) COLLATE sample.nd589"), List.of("sample.nd589d", ND))) {
            long owner = setup.table(types.get(0), row("East", 1), row("x", 1));
            long linked = setup.table(types.get(1), row("east", 2), row("EAST", 4), row("y", 8));
            assertThat(joined(setup.run(aligned(X, "s1"), byKey(owner), byKey(linked)))).as(types.toString())
                    .containsExactly("East=6", "x=null", "+y=8");
        }
        // Neither does.
        for (List<String> types : List.of(List.of("sample.text589", TEXT), List.of("varchar(40)", "sample.text589"),
                List.of(TEXT, "text COLLATE \"C\""), List.of("text COLLATE \"en-x-icu\"", TEXT), List.of("name", TEXT),
                List.of("text COLLATE \"C\"", "name"))) {
            long owner = setup.table(types.get(0), row("East", 1), row("x", 1));
            long linked = setup.table(types.get(1), row("east", 2), row("x", 8), row("East", 16));
            assertThat(joined(setup.run(aligned(X, "s1"), byKey(owner), byKey(linked)))).as(types.toString())
                    .containsExactlyInAnyOrder("East=16", "x=8", "+east=2");
        }
    }

    /** Without the cast it would depend on which one comes first. */
    @Test
    void postgresPadsAndCutsNothingWhateverTheOrder() throws SQLException {
        Setup setup = new Setup(DatabaseKind.POSTGRESQL);
        long padded = setup.table("char(6)", row("ab", 1), row("cd", 2));
        long varchar = setup.table("varchar(40)", row("ab", 4), row("ab ", 8), row("CD", 16));
        assertThat(joined(setup.run(aligned(X, "s1"), byKey(padded), byKey(varchar))))
                .containsExactlyInAnyOrder("ab    =4", "cd    =null", "+ab =8", "+CD=16");
        assertThat(joined(setup.run(aligned(X, "s1"), byKey(varchar), byKey(padded))))
                .containsExactlyInAnyOrder("ab=1", "ab =null", "CD=null", "+cd    =2");

        String cut = "n".repeat(63);
        long name = setup.table("name", row(cut, 1));
        long text = setup.table(TEXT, row(cut + "x", 2), row(cut + "y", 4));
        assertThat(joined(setup.run(aligned(X, "s1"), byKey(name), byKey(text))))
                .containsExactly(cut + "=null", "+" + cut + "x=2", "+" + cut + "y=4");
        assertThat(joined(setup.run(aligned(X, "s1"), byKey(text), byKey(name))))
                .containsExactly(cut + "x=null", cut + "y=null", "+" + cut + "=1");
    }

    /** Known limit: neither can be shown (架构 §2.8.5), so by value they are the same, and two of them are ambiguous. */
    @Test
    void postgresInfinityIsTakenForNull() throws SQLException {
        Setup setup = new Setup(DatabaseKind.POSTGRESQL);
        long nullDay = setup.table(row("o", null, null, 1), row("o", null, "2026-06-01", 1));
        long infinite = setup.table(row("l", null, "infinity", 2), row("l", null, "2026-06-01", 4));
        long both = setup.table(row("l", null, "infinity", 2), row("l", null, null, 4));
        List<ReportQuery.Group> byDay = List.of(group(X, DAY, null, ASC));
        ReportQuery.Level sums = aggregates(List.of(X), SUM);

        assertThat(joined(setup.run(aligned(X, "s1"), query(nullDay, byDay, sums), query(infinite, byDay, sums))))
                .containsExactly("2026-06-01=4", "null=2");
        assertDataInvalid(setup.failure(aligned(X, "s1"), query(nullDay, byDay, sums), query(both, byDay, sums)),
                ReportKeyDetails.KEY_AMBIGUOUS, X, "s1");
        assertDataInvalid(setup.failure(aligned(X, "s1"), query(both, byDay, sums), query(nullDay, byDay, sums)),
                ReportKeyDetails.KEY_AMBIGUOUS, X, null);
    }

    // ---- one snapshot, one connection, one timeout ------------------------------------------------------------------------------

    /**
     * After the first source has been read, someone adds rows to the second, and to the first, which the alignment reads again.
     * With {@code READ COMMITTED}, the default of PostgreSQL, they would be seen.
     */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void rowsAddedBetweenTheSourcesAreNotSeen(DatabaseKind kind) throws SQLException {
        Setup setup = new Setup(kind);
        long owner = setup.table(row("b", 1));
        long linked = setup.table(row("b", 2));
        String[] inserts = {"INSERT INTO " + setup.nameOf(owner) + " (k, amount) VALUES ('a', 4)",
                "INSERT INTO " + setup.nameOf(linked) + " (k, amount) VALUES ('a', 8), ('b', 16)"};
        int[] written = {0};
        JdbcResultMapper mapper = new JdbcResultMapper();
        setup.mapper = (rs, index, column, database, zone) -> {
            Object value = mapper.read(rs, index, column, database, zone);
            if (written[0] == 0 && "b".equals(value)) {
                written[0]++;
                asSuperuser(kind, inserts);
            }
            return value;
        };

        Map<String, ReportRows> result = setup.run(aligned(X, "s1"), byKey(owner), byKey(linked));

        assertThat(written[0]).isEqualTo(1);
        assertThat(joined(result)).containsExactly("b=2");
        // They were there to be seen.
        assertThat(joined(setup.run(aligned(X, "s1"), byKey(owner), byKey(linked)))).containsExactly("a=8", "b=18");
    }

    /** Remembers the connections it has lent. */
    DatasourcePoolRegistry watched(List<Connection> borrowed) throws SQLException {
        DatasourcePoolRegistry registry = spy(pools);
        doAnswer(call -> {
            Connection connection = pools.borrow(call.getArgument(0));
            borrowed.add(connection);
            return connection;
        }).when(registry).borrow(anyLong());
        return registry;
    }

    static SqlGenerator sleeping(DatabaseKind kind, double seconds) {
        String sleep = kind == DatabaseKind.POSTGRESQL ? "CAST(pg_sleep(" + seconds + ") AS text)" : "SLEEP(" + seconds + ")";
        return (ir, database) -> {
            RenderedSql sql = new AstSqlGenerator().generate(ir, database);
            return new RenderedSql("SELECT q.* FROM (" + sql.sql() + ") q CROSS JOIN (SELECT " + sleep + " AS z) s"
                    + " WHERE s.z IS NOT NULL", sql.params());
        };
    }

    /** 3 sources of 0.4 seconds have a second together. Whatever goes wrong, the connection is given back. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void allSourcesShareOneConnectionAndOneTimeout(DatabaseKind kind, CapturedOutput output) throws SQLException {
        Setup setup = new Setup(kind);
        List<Connection> borrowed = new ArrayList<>();
        setup.registry = watched(borrowed);
        long table = setup.table(row("b", 1));
        ReportQuery[] three = {byKey(table), byKey(table), byKey(table)};

        ReportTimeBudget budget = new ReportTimeBudget(Duration.ofSeconds(30));
        setup.generator = sleeping(kind, 0.4);
        setup.run(budget, aligned(X, "s1", "s2"), three);
        assertThat(borrowed).hasSize(1);
        assertThat(budget.remaining()).isBetween(Duration.ofSeconds(20), Duration.ofMillis(28_800));

        setup.timeoutSeconds = 1;
        // More often than the pool has connections.
        for (int i = 0; i < 6; i++) {
            long started = System.nanoTime();
            ApiException e = setup.failure(aligned(X, "s1", "s2"), three);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(2500));
            assertThat(e.code()).isEqualTo(ErrorCode.QUERY_TIMEOUT);
            assertThat(e.details()).isEqualTo(new QueryTimeoutDetails(1));
        }
        assertThat(failures(output)).hasSize(6).allMatch(l -> l.contains("error=QUERY_TIMEOUT"));

        // Another call of the same report has what is left, and none after that.
        setup.timeoutSeconds = 30;
        ReportTimeBudget nearlySpent = new ReportTimeBudget(Duration.ofSeconds(30));
        nearlySpent.spend(Duration.ofMillis(29_400));
        int before = borrowed.size();
        for (int i = 0; i < 2; i++) {
            ApiException e = catchThrowableOfType(ApiException.class, () -> setup.run(nearlySpent, List.of(), three));
            assertThat(e.code()).isEqualTo(ErrorCode.QUERY_TIMEOUT);
            assertThat(e.details()).isEqualTo(new QueryTimeoutDetails(30));
            assertThat(nearlySpent.remaining()).isZero();
        }
        assertThat(borrowed).hasSize(before + 1);
        for (Connection connection : borrowed) {
            assertThat(connection.isClosed()).isTrue();
        }
    }

    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void aFailureGivesTheConnectionBackAndNamesTheSource(DatabaseKind kind, CapturedOutput output) throws SQLException {
        Setup setup = new Setup(kind);
        List<Connection> borrowed = new ArrayList<>();
        setup.registry = watched(borrowed);
        long owner = setup.table(row("a", 1));
        long linked = setup.table(row("a", 1), row("b", 1), row("c", 1));

        setup.maxRows = 2;
        ApiException tooMany = setup.failure(aligned(X, "s1"), byKey(owner), byKey(linked));

        assertThat(tooMany.details()).isEqualTo(new QueryRowsLimitDetails("QUERY_ROWS", 2, "s1"));
        assertThat(executions(output)).singleElement().asString().contains("datasetId=" + owner + " ", "statementCount=2");
        assertThat(failures(output)).singleElement().asString().contains("datasetId=" + linked + " ",
                "error=REPORT_TOO_LARGE", "statementIndex=1 reportId=7");
        // As many groups as the limit allows, in each source.
        setup.maxRows = 3;
        assertThat(joined(setup.run(aligned(X, "s1"), byKey(linked), byKey(linked)))).containsExactly("a=1", "b=1", "c=1");
        assertThat(borrowed).hasSize(2);
        for (Connection connection : borrowed) {
            assertThat(connection.isClosed()).isTrue();
        }
    }

    // ---- errors of a statement across the sources ----------------------------------------------------------------------------

    /** The column is gone. The first statement reads both sources, and its error may be about either. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void anErrorAcrossTheSourcesIsAsStrictAsForTheStrictest(DatabaseKind kind, CapturedOutput output) throws SQLException {
        Setup setup = new Setup(kind);
        long gone = setup.table(row("a", 1));
        long table = setup.table(row("a", 1));
        long sql = setup.sqlOf(table);
        asSuperuser(kind, "ALTER TABLE " + setup.nameOf(gone) + " RENAME COLUMN k TO leak589");
        asSuperuser(kind, "ALTER TABLE " + setup.nameOf(gone) + " RENAME COLUMN channel TO k589");
        String code = kind == DatabaseKind.POSTGRESQL ? "42703" : "1054";
        ReportQuery generic = new ReportQuery(QueryEntry.REPORT_DATA, table, List.of(), byKey(table).groups(),
                byKey(table).levels(), true);

        ApiException withSql = setup.failure(aligned(X, "s1"), byKey(gone), byKey(sql));
        assertThat(withSql.getMessage()).isEqualTo("SQL 数据集查询失败（数据库错误码 " + code + "），请联系管理员处理");
        assertThat(withSql.details()).isEqualTo(new QueryFailedDetails(code));

        ApiException tables = setup.failure(aligned(X, "s1"), byKey(table), byKey(gone));
        assertThat(tables.getMessage()).isEqualTo("表 " + setup.nameOf(table) + " 或 " + setup.nameOf(gone)
                + " 在数据源里已不存在或结构已变化，请重新同步元数据");

        setup.role = Role.ADMIN;
        ApiException oneIsGeneric = setup.failure(aligned(X, "s1"), byKey(gone), generic);
        assertThat(oneIsGeneric.getMessage()).isEqualTo("报表取数失败，请联系报表所有者");
        assertThat(oneIsGeneric.details()).isNull();

        assertThat(failures(output)).hasSize(3).allMatch(l -> l.contains("statementIndex=1 "));
        assertThat(executions(output)).isEmpty();
    }

    /** The same sources, as an EDITOR before and after the datasource is restricted, and as an ADMIN. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void withoutTheGrantNothingIsRead(DatabaseKind kind) throws SQLException {
        Setup setup = new Setup(kind);
        List<Connection> borrowed = new ArrayList<>();
        setup.registry = watched(borrowed);
        long owner = setup.table(row("a", 1));
        List<SourceQuery> sources = new ArrayList<>();
        for (long dataset : List.of(owner, setup.sqlOf(owner))) {
            sources.add(new SourceQuery("s" + sources.size(), new ReportQuery(QueryEntry.REPORT_PREVIEW, dataset, List.of(),
                    byKey(dataset).groups(), byKey(dataset).levels(), false)));
        }
        ReportSourcesQuery request = new ReportSourcesQuery(sources, aligned(X, "s1"),
                new ReportTimeBudget(Duration.ofSeconds(30)));

        QueryContext editor = QueryContext.ofReport(589_589, Role.EDITOR, QueryEntry.REPORT_PREVIEW, null);
        assertThat(joined(setup.service().runReport(request, editor))).containsExactly("a=1");
        assertThat(borrowed).hasSize(1);

        jdbc.sql("UPDATE datasource SET access_mode = 'GRANTED' WHERE id = ?").param(setup.datasource).update();
        try {
            assertThat(catchThrowableOfType(ApiException.class, () -> setup.service().runReport(request, editor)))
                    .isNotNull().extracting(ApiException::code).isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED);
            assertThat(borrowed).hasSize(1);
            assertThat(joined(setup.service().runReport(request,
                    QueryContext.ofReport(589_589, Role.ADMIN, QueryEntry.REPORT_PREVIEW, null)))).containsExactly("a=1");
        } finally {
            jdbc.sql("UPDATE datasource SET access_mode = 'ALL_EDITORS' WHERE id = ?").param(setup.datasource).update();
        }
    }

    /** Texts that MySQL and MariaDB cannot number are refused before they could be aligned. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void longTextsAreRefusedExceptOnPostgres(DatabaseKind kind) throws SQLException {
        Setup setup = new Setup(kind);
        String prefix = "a".repeat(1100);
        long owner = setup.table(TEXT, row(prefix + "x", 1), row(prefix + "y", 1));
        long linked = setup.table(TEXT, row(prefix + "y", 2));

        if (kind == DatabaseKind.POSTGRESQL) {
            assertThat(joined(setup.run(aligned(X, "s1"), byKey(owner), byKey(linked))))
                    .containsExactly(prefix + "x=null", prefix + "y=2");
        } else {
            assertThat(setup.failure(aligned(X, "s1"), byKey(owner), byKey(linked)).getMessage())
                    .isEqualTo(ReportQueryIT.LONG_TEXT);
        }
    }
}
