package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.aibi.common.crypto.CredentialCipher;
import org.aibi.datasource.SampleMariaDb;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.report.template.Templates;
import org.aibi.report.template.Templates.Sample;
import org.aibi.support.SampleMysql;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** For the {@code Report*IT} that query: the sample orders of each database, and sample templates on them. */
abstract class SalesReportHttp extends ReportHttp {

    @Autowired
    CredentialCipher cipher;

    private final Map<DatabaseKind, SalesDataset> salesByKind = new EnumMap<>(DatabaseKind.class);

    record SalesDataset(long datasourceId, long datasetId, Map<String, Long> fieldsByColumn) {

        long field(String column) {
            return fieldsByColumn.get(column);
        }
    }

    @BeforeEach
    void initSalesDatasets() {
        salesByKind.clear();
    }

    SalesDataset sales(DatabaseKind kind) {
        return salesByKind.computeIfAbsent(kind, this::insertSalesDataset);
    }

    private SalesDataset insertSalesDataset(DatabaseKind kind) {
        return insertTable(insertDatasource(kind), "sales_orders", "order_id INTEGER 订单号", "order_date DATE 订单日期",
                "created_at DATETIME 创建时间", "region STRING 区域", "city STRING 城市", "channel STRING 渠道",
                "customer_name STRING 客户", "category STRING 品类", "quantity INTEGER 数量", "amount DECIMAL 金额",
                "is_paid BOOLEAN 已付款", "product_name STRING 商品");
    }

    /** The table {@code regions} in the datasource of {@link #sales}. */
    SalesDataset regions(DatabaseKind kind) {
        return insertTable(sales(kind).datasourceId(), "regions", "region_code STRING 区域代码", "region_name STRING 区域名",
                "manager STRING 负责人");
    }

    /** One to connect to, with access by grant. */
    long insertDatasource(DatabaseKind kind) {
        ConnectionSpec spec = readerSpec(kind);
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext,
                                        timezone, privilege_level, privilege_checked_at, access_mode, owner_id,
                                        created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(), 'GRANTED', ?, now(), now())
                RETURNING id""")
                .params(uniqueName(), kind.name(), spec.host(), spec.port(), spec.database(), spec.username(),
                        cipher.encrypt(spec.password()), adminId)
                .query(Long.class).single();
    }

    /** @param columns name, data type and display name each */
    SalesDataset insertTable(long datasourceId, String table, String... columns) {
        long datasetId = jdbc.sql("""
                INSERT INTO dataset (name, kind, datasource_id, source_schema, source_table, owner_id, created_at,
                                     updated_at)
                VALUES (?, 'TABLE', ?, 'sample', ?, ?, now(), now()) RETURNING id""")
                .params(uniqueName(), datasourceId, table, adminId).query(Long.class).single();

        Map<String, Long> fieldIds = new LinkedHashMap<>();
        int ordinal = 1;
        for (String column : columns) {
            String[] col = column.split(" ");
            long fid = jdbc.sql("""
                    INSERT INTO dataset_field (dataset_id, column_name, ordinal, db_type, data_type, tz_aware,
                                               display_name, role, hidden)
                    VALUES (?, ?, ?, 'x', ?, false, ?, 'DIMENSION', false) RETURNING id""")
                    .params(datasetId, col[0], ordinal++, col[1], col[2]).query(Long.class).single();
            fieldIds.put(col[0], fid);
        }
        return new SalesDataset(datasourceId, datasetId, fieldIds);
    }

    private static ConnectionSpec readerSpec(DatabaseKind kind) {
        return switch (kind) {
            case POSTGRESQL -> SamplePg.spec(SamplePg.READER, SamplePg.READER_PASSWORD);
            case MYSQL -> SampleMysql.spec(SampleMysql.READER, SampleMysql.READER_PASSWORD);
            case MARIADB -> SampleMariaDb.reader();
        };
    }

    static Connection superuser(DatabaseKind kind) throws SQLException {
        return switch (kind) {
            case POSTGRESQL -> SamplePg.raw(SamplePg.SUPERUSER, SamplePg.SUPERUSER_PASSWORD);
            case MYSQL -> SampleMysql.raw(SampleMysql.SUPERUSER, SampleMysql.SUPERUSER_PASSWORD);
            case MARIADB -> SampleMariaDb.admin();
        };
    }

    /** As {@link #superuser}, on the sample database itself. */
    static void execute(DatabaseKind kind, String sql) throws SQLException {
        try (Connection connection = superuser(kind); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    static Sample sample(String fileName) {
        return Templates.samples("valid").stream()
                .filter(s -> s.name().endsWith(fileName)).findFirst().orElseThrow();
    }

    /** Columns by the field IDs of {@code dataset-fixture.json}; 100 × the dataset ID and a number. */
    private static final Map<Long, String> FIXTURE_COLUMNS = Map.ofEntries(Map.entry(101L, "order_id"),
            Map.entry(102L, "order_date"), Map.entry(103L, "created_at"), Map.entry(104L, "region"),
            Map.entry(105L, "city"), Map.entry(106L, "channel"), Map.entry(107L, "customer_name"),
            Map.entry(108L, "category"), Map.entry(109L, "quantity"), Map.entry(110L, "amount"),
            Map.entry(201L, "region_code"), Map.entry(202L, "region_name"), Map.entry(203L, "manager"),
            Map.entry(301L, "region_code"), Map.entry(302L, "region_name"), Map.entry(303L, "manager"));

    /** Every source of the sample is on {@code sales}. */
    static JsonNode remapSample(ObjectNode rawTemplate, SalesDataset sales) {
        return remapSample(rawTemplate, Map.of(1L, sales));
    }

    /** Remaps the dataset and field IDs of the fixture in a sample template to live datasets, by fixture dataset ID. */
    static JsonNode remapSample(ObjectNode rawTemplate, Map<Long, SalesDataset> datasets) {
        ObjectNode copy = (ObjectNode) JSON.readTree(rawTemplate.toString());
        for (JsonNode source : copy.get("sources")) {
            ((ObjectNode) source).put("datasetId", datasets.get(source.get("datasetId").asLong()).datasetId());
            source.path("filters").forEach(filter -> remapField(filter, datasets));
            source.path("links").forEach(link -> remapField(link, datasets));
        }
        for (JsonNode cell : copy.get("cells")) {
            JsonNode content = cell.get("content");
            if (content.has("fieldId")) {
                remapField(content, datasets);
            }
            content.path("sorts").forEach(sort -> remapField(sort, datasets));
        }
        return copy;
    }

    private static void remapField(JsonNode node, Map<Long, SalesDataset> datasets) {
        long oldId = node.get("fieldId").asLong();
        String column = FIXTURE_COLUMNS.get(oldId);
        assertThat(column).as("unknown fixture fieldId %d", oldId).isNotNull();
        ((ObjectNode) node).put("fieldId", datasets.get(oldId / 100).field(column));
    }
}
