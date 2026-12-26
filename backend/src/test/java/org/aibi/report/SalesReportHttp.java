package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;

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
    }

    @BeforeEach
    void initSalesDatasets() {
        salesByKind.clear();
    }

    SalesDataset sales(DatabaseKind kind) {
        return salesByKind.computeIfAbsent(kind, this::insertSalesDataset);
    }

    private SalesDataset insertSalesDataset(DatabaseKind kind) {
        ConnectionSpec spec = readerSpec(kind);
        long dsId = jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext,
                                        timezone, privilege_level, privilege_checked_at, access_mode, owner_id,
                                        created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(), 'GRANTED', ?, now(), now())
                RETURNING id""")
                .params(uniqueName(), kind.name(), spec.host(), spec.port(), spec.database(), spec.username(),
                        cipher.encrypt(spec.password()), adminId)
                .query(Long.class).single();

        long datasetId = jdbc.sql("""
                INSERT INTO dataset (name, kind, datasource_id, source_schema, source_table, owner_id, created_at,
                                     updated_at)
                VALUES (?, 'TABLE', ?, 'sample', 'sales_orders', ?, now(), now()) RETURNING id""")
                .params(uniqueName(), dsId, adminId).query(Long.class).single();

        Map<String, Long> fieldIds = new LinkedHashMap<>();
        List<String[]> cols = List.of(
                new String[] {"order_id", "INTEGER", "订单号"},
                new String[] {"order_date", "DATE", "订单日期"},
                new String[] {"created_at", "DATETIME", "创建时间"},
                new String[] {"region", "STRING", "区域"},
                new String[] {"city", "STRING", "城市"},
                new String[] {"channel", "STRING", "渠道"},
                new String[] {"customer_name", "STRING", "客户"},
                new String[] {"category", "STRING", "品类"},
                new String[] {"quantity", "INTEGER", "数量"},
                new String[] {"amount", "DECIMAL", "金额"},
                new String[] {"is_paid", "BOOLEAN", "已付款"});
        int ordinal = 1;
        for (String[] col : cols) {
            long fid = jdbc.sql("""
                    INSERT INTO dataset_field (dataset_id, column_name, ordinal, db_type, data_type, tz_aware,
                                               display_name, role, hidden)
                    VALUES (?, ?, ?, 'x', ?, false, ?, 'DIMENSION', false) RETURNING id""")
                    .params(datasetId, col[0], ordinal++, col[1], col[2]).query(Long.class).single();
            fieldIds.put(col[0], fid);
        }
        return new SalesDataset(dsId, datasetId, fieldIds);
    }

    private static ConnectionSpec readerSpec(DatabaseKind kind) {
        return switch (kind) {
            case POSTGRESQL -> SamplePg.spec(SamplePg.READER, SamplePg.READER_PASSWORD);
            case MYSQL -> SampleMysql.spec(SampleMysql.READER, SampleMysql.READER_PASSWORD);
            case MARIADB -> SampleMariaDb.reader();
        };
    }

    static Sample sample(String fileName) {
        return Templates.samples("valid").stream()
                .filter(s -> s.name().endsWith(fileName)).findFirst().orElseThrow();
    }

    /** Remaps fixture dataset ID (1) and field IDs (101..110) in a sample template to a live {@link SalesDataset}. */
    static JsonNode remapSample(ObjectNode rawTemplate, SalesDataset sales) {
        Map<Long, String> fixtureColumns = Map.of(
                101L, "order_id",
                102L, "order_date",
                103L, "created_at",
                104L, "region",
                105L, "city",
                106L, "channel",
                107L, "customer_name",
                108L, "category",
                109L, "quantity",
                110L, "amount");
        ObjectNode copy = (ObjectNode) JSON.readTree(rawTemplate.toString());
        for (JsonNode src : copy.get("sources")) {
            ObjectNode s = (ObjectNode) src;
            s.put("datasetId", sales.datasetId());
            if (s.has("filters")) {
                for (JsonNode f : s.get("filters")) {
                    remapField((ObjectNode) f, fixtureColumns, sales);
                }
            }
        }
        for (JsonNode cell : copy.get("cells")) {
            ObjectNode content = (ObjectNode) cell.get("content");
            if (content.has("fieldId")) {
                remapField(content, fixtureColumns, sales);
            }
            if (content.has("sorts")) {
                for (JsonNode sort : content.get("sorts")) {
                    remapField((ObjectNode) sort, fixtureColumns, sales);
                }
            }
        }
        return copy;
    }

    private static void remapField(ObjectNode node, Map<Long, String> fixtureColumns, SalesDataset sales) {
        long oldId = node.get("fieldId").asLong();
        String column = fixtureColumns.get(oldId);
        assertThat(column).as("unknown fixture fieldId %d", oldId).isNotNull();
        node.put("fieldId", sales.fieldsByColumn().get(column));
    }
}
