package org.aibi.query;

import static org.aibi.query.CrossDbAssert.row;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;

import tools.jackson.databind.json.JsonMapper;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.SortKey;
import org.aibi.query.ir.Source;
import org.aibi.query.request.FieldValuesQuery;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.QueryResult;
import org.aibi.query.result.TimeGrain;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 架构 §2.8.5: special values are mapped only at output, after filtering, grouping and sorting. */
@SpringBootTest(properties = "bi.query.field-values-limit=4")
@Import(TestcontainersConfig.class)
class PgSpecialValuesIT {

    static final ColumnRef ID = ColumnRef.of("id", DataType.INTEGER);
    static final ColumnRef N = ColumnRef.of("n", DataType.DECIMAL);
    static final ColumnRef F = ColumnRef.of("f", DataType.DECIMAL);
    static final ColumnRef D = ColumnRef.of("d", DataType.DATE);
    static final ColumnRef T = ColumnRef.of("t", DataType.DATETIME);
    static final ColumnRef Z = new ColumnRef("z", DataType.DATETIME, true);

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

    @Autowired
    QueryService queries;

    @Autowired
    JsonMapper json;

    @BeforeAll
    static void fixture() throws SQLException {
        // Query sessions are read-only and separate from setup, so they cannot see a session-local TEMP table.
        SamplePg.asSuperuser("""
                CREATE TABLE sample.special_248 (id int, n numeric, f float8, d date, t timestamp, z timestamptz)
                """, "GRANT SELECT ON sample.special_248 TO bi_reader", """
                INSERT INTO sample.special_248 VALUES
                    (1, 'Infinity', 'Infinity', 'infinity', 'infinity', 'infinity'),
                    (2, '-Infinity', '-Infinity', '-infinity', '-infinity', '-infinity'),
                    (3, 'NaN', 'NaN', '10000-01-01', '10000-01-01', '9999-12-31 23:00:00+00'),
                    (4, NULL, NULL, '0001-01-01 BC', '0001-01-01 BC', '10000-01-01 00:30:00+00'),
                    (5, 1.20, 2.5, '0001-01-01', '0001-01-01', NULL),
                    (6, NULL, NULL, '9999-12-31', '9999-12-31 23:59:59', NULL)
                """, """
                CREATE TABLE sample.bounds_248 (id int, d date, t timestamp, z timestamptz)
                """, "GRANT SELECT ON sample.bounds_248 TO bi_reader", """
                INSERT INTO sample.bounds_248 VALUES
                    (1, '4714-11-24 BC', '4714-11-24 BC', '4714-11-24 00:00:00+00 BC'),
                    (2, '0001-01-01 BC', '0001-01-01 BC', '0001-01-01 12:00:00+00 BC'),
                    (3, '2024-01-01', '2024-01-01', '2024-01-01 12:00:00+00'),
                    (4, '300000-01-01', '294276-12-31 23:59:59', '294276-12-31 23:59:59+00'),
                    (5, '300000-01-01', NULL, NULL),
                    (6, '300000-04-01', NULL, NULL),
                    (7, '5874897-12-31', NULL, NULL)
                """);
    }

    @AfterAll
    static void dropFixture() throws SQLException {
        SamplePg.asSuperuser("DROP TABLE IF EXISTS sample.special_248, sample.bounds_248");
    }

    long datasource(String zone) {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, 'POSTGRESQL', ?, ?, ?, ?, ?, ?, 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), now(), now()) RETURNING id""")
                .params("q248-" + zone, SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER,
                        cipher.encrypt(SamplePg.READER_PASSWORD), zone, TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    QueryResult run(long datasource, Projection projection, Condition filter, List<SortKey> sorts) {
        QueryIr ir = new QueryIr(datasource, new Source.Table("sample", "special_248"), projection, filter, sorts, 10);
        return queries.run(ir, new QueryContext(1, Role.EDITOR, QueryEntry.CHART_DATA));
    }

    @Test
    void detailChecksYearsAfterZoneConversion() {
        QueryResult result = run(datasource("Asia/Shanghai"), new Projection.Detail(List.of(ID, N, F, D, T, Z)),
                Condition.none(), List.of(SortKey.asc(0)));
        assertThat(json.writeValueAsString(result)).contains("""
                [[1,null,null,null,null,null],[2,null,null,null,null,null],\
                [3,null,null,null,null,null],[4,null,null,null,null,null],\
                [5,1.20,2.5,"0001-01-01","0001-01-01T00:00:00",null],\
                [6,null,null,"9999-12-31","9999-12-31T23:59:59",null]]""");

        QueryResult ny = run(datasource("America/New_York"), new Projection.Detail(List.of(Z)),
                new Condition.Compare(ID, Condition.Operator.EQ, 4L), List.of());
        assertThat(json.writeValueAsString(ny)).contains("9999-12-31T19:30:00");
    }

    @Test
    void aggregatedAndTruncatedInfinitiesBecomeNull() {
        Projection projection = new Projection.Aggregated(List.of(new Projection.Dimension(Z, TimeGrain.DAY)),
                List.of(new Projection.Measure(F, Aggregation.SUM), new Projection.Measure(D, Aggregation.MAX)));
        QueryResult result = run(datasource("UTC"), projection, new Condition.Compare(ID, Condition.Operator.EQ, 1L),
                List.of());
        assertThat(result.rows()).containsExactly(row(null, null, null));
    }

    @Test
    void extremeDatesKeepDistinctGroupsAlongsideOrdinaryDates() {
        long source = datasource("Europe/London");
        var ordinary = row(LocalDate.of(2024, 1, 1), 1L); // Monday, also the start of every larger interval.
        for (TimeGrain grain : TimeGrain.values()) {
            var rows = buckets(source, D, grain);
            if (grain == TimeGrain.YEAR) {
                assertThat(rows).containsExactly(row(null, 1L), row(null, 1L), ordinary, row(null, 3L), row(null, 1L));
            } else {
                assertThat(rows).containsExactly(row(null, 1L), row(null, 1L), ordinary,
                        row(null, 2L), row(null, 1L), row(null, 1L));
            }
        }
    }

    @Test
    void timestampExtremesCanCrossTheLocalTimestampRangeInEitherDirection() {
        long west = datasource("America/Los_Angeles");
        long east = datasource("Asia/Singapore");
        for (TimeGrain grain : TimeGrain.values()) {
            for (var rows : List.of(buckets(west, T, grain), buckets(west, Z, grain), buckets(east, Z, grain))) {
                assertThat(rows).containsExactly(row(null, 1L), row(null, 1L), row(LocalDate.of(2024, 1, 1), 1L),
                        row(null, 1L));
            }
        }
    }

    List<List<Object>> buckets(long datasource, ColumnRef column, TimeGrain grain) {
        Projection projection = new Projection.Aggregated(List.of(new Projection.Dimension(column, grain)),
                List.of(new Projection.Measure(ID, Aggregation.COUNT)));
        QueryIr ir = new QueryIr(datasource, new Source.Table("sample", "bounds_248"), projection,
                new Condition.IsNull(column, true), List.of(SortKey.asc(0)), 10);
        return queries.run(ir, new QueryContext(1, Role.EDITOR, QueryEntry.CHART_DATA)).rows();
    }

    @Test
    void fieldValuesOmitUnrepresentableCells() {
        long dataset = jdbc.sql("""
                INSERT INTO dataset (name, kind, datasource_id, source_schema, source_table, owner_id, created_at, updated_at)
                SELECT 'q248', 'TABLE', id, 'sample', 'special_248', owner_id, now(), now()
                FROM datasource WHERE id = ? RETURNING id""").param(datasource("Asia/Tokyo")).query(Long.class).single();
        try {
            int ordinal = 0;
            for (ColumnRef column : List.of(N, F, D, T, Z)) {
                long field = jdbc.sql("""
                        INSERT INTO dataset_field (dataset_id, column_name, ordinal, db_type, data_type, tz_aware,
                                                   display_name, role)
                        VALUES (?, ?, ?, ?, ?, ?, ?, 'DIMENSION') RETURNING id""")
                        .params(dataset, column.name(), ++ordinal, column.type().name(), column.type().name(),
                                column.tzAware(), column.name()).query(Long.class).single();
                for (QueryEntry entry : List.of(QueryEntry.FIELD_VALUES, QueryEntry.DASHBOARD_FILTER_VALUES)) {
                    var result = queries.listFieldValues(new FieldValuesQuery(entry, dataset, field, null),
                            new QueryContext(1, Role.EDITOR, entry));
                    // Only d and t have more than four distinct SQL values, even though just two are printable.
                    assertThat(result.truncated()).isEqualTo(column.equals(D) || column.equals(T));
                    assertThat(result.values()).as("%s %s", entry, column.name()).containsExactlyElementsOf(switch (column.name()) {
                        case "n" -> List.of(new BigDecimal("1.20"));
                        case "f" -> List.of(new BigDecimal("2.5"));
                        case "d" -> List.of(LocalDate.of(1, 1, 1), LocalDate.of(9999, 12, 31));
                        case "t" -> List.of(LocalDate.of(1, 1, 1).atStartOfDay(),
                                LocalDate.of(9999, 12, 31).atTime(23, 59, 59));
                        case "z" -> List.of();
                        default -> throw new AssertionError(column);
                    });
                }
            }
        } finally {
            jdbc.sql("DELETE FROM dataset WHERE id = ?").param(dataset).update();
        }
    }
}
