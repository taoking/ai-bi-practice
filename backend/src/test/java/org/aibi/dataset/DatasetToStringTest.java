package org.aibi.dataset;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;

import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.FieldRole;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Verifies CR-004 §4.3: types in {@code org.aibi.dataset} that hold SQL text omit the SQL literal from
 * {@link Object#toString()} (printing its length or {@code null}), while keeping non-sensitive fields and
 * Jackson serialization of {@code DatasetResponse.sql} intact.
 */
class DatasetToStringTest {

    private static final String SENTINEL_LITERAL = "SECRET_CUSTOMER_PHONE_13800138000";
    private static final String SAMPLE_SQL =
            "SELECT id, region FROM sample.sales_orders WHERE phone = '" + SENTINEL_LITERAL + "'";
    private static final Instant NOW = Instant.parse("2026-12-20T00:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void datasetRedactsSqlTextAndKeepsNonSensitiveFields() {
        Dataset sqlDataset = new Dataset(42L, "Orders SQL", "desc", DatasetKind.SQL, 7L, null, null,
                SAMPLE_SQL, 3L, 2L, NOW, NOW);

        String rendered = sqlDataset.toString();

        assertThat(rendered)
                .doesNotContain(SENTINEL_LITERAL)
                .doesNotContain("SELECT")
                .contains("id=42")
                .contains("name=Orders SQL")
                .contains("kind=SQL")
                .contains("datasourceId=7")
                .contains("sqlLength=" + SAMPLE_SQL.length())
                .contains("ownerId=3")
                .contains("version=2");

        // Wrapper record delegating to Dataset.toString() must also stay redacted.
        String rowRendered = new DatasetQueries.Row(sqlDataset, 5L).toString();
        assertThat(rowRendered)
                .doesNotContain(SENTINEL_LITERAL)
                .doesNotContain("SELECT")
                .contains("sqlLength=" + SAMPLE_SQL.length())
                .contains("fieldCount=5");
    }

    @Test
    void datasetHandlesNullAndEmptySqlText() {
        Dataset tableDataset = new Dataset(11L, "Regions", null, DatasetKind.TABLE, 5L, "sample", "regions",
                null, 1L, 0L, NOW, NOW);
        assertThat(tableDataset.toString())
                .contains("kind=TABLE")
                .contains("sourceSchema=sample")
                .contains("sourceTable=regions")
                .contains("sqlLength=null");

        Dataset emptySql = new Dataset(12L, "Empty", null, DatasetKind.SQL, 5L, null, null,
                "", 1L, 0L, NOW, NOW);
        assertThat(emptySql.toString()).contains("sqlLength=0");
    }

    @Test
    void datasetRequestsRedactSqlAndHandleNull() {
        DatasetRequests.CreateSql create = new DatasetRequests.CreateSql("SQL DS", "note", 9L, SAMPLE_SQL);
        assertThat(create.toString())
                .doesNotContain(SENTINEL_LITERAL)
                .doesNotContain("SELECT")
                .contains("DatasetRequests.CreateSql[")
                .contains("name=SQL DS")
                .contains("description=note")
                .contains("datasourceId=9")
                .contains("sqlLength=" + SAMPLE_SQL.length());
        assertThat(new DatasetRequests.CreateSql("SQL DS", null, 9L, null).toString())
                .contains("sqlLength=null");

        DatasetRequests.SqlDryRun dryRun = new DatasetRequests.SqlDryRun(9L, SAMPLE_SQL);
        assertThat(dryRun.toString())
                .doesNotContain(SENTINEL_LITERAL)
                .doesNotContain("SELECT")
                .contains("DatasetRequests.SqlDryRun[")
                .contains("datasourceId=9")
                .contains("sqlLength=" + SAMPLE_SQL.length());
        assertThat(new DatasetRequests.SqlDryRun(9L, null).toString())
                .contains("sqlLength=null");

        DatasetRequests.UpdateSql update = new DatasetRequests.UpdateSql(SAMPLE_SQL, 4L);
        assertThat(update.toString())
                .doesNotContain(SENTINEL_LITERAL)
                .doesNotContain("SELECT")
                .contains("DatasetRequests.UpdateSql[")
                .contains("sqlLength=" + SAMPLE_SQL.length())
                .contains("version=4");
        assertThat(new DatasetRequests.UpdateSql(null, 4L).toString())
                .contains("sqlLength=null");
    }

    @Test
    void datasetResponseRedactsSqlInToStringWithoutAffectingJacksonSerialization() throws Exception {
        Dataset sqlDataset = new Dataset(42L, "Orders SQL", "desc", DatasetKind.SQL, 7L, null, null,
                SAMPLE_SQL, 3L, 2L, NOW, NOW);
        List<DatasetField> fields = List.of(new DatasetField(
                100L, 42L, "id", 0, "int4", DataType.INTEGER, false, "ID", FieldRole.DIMENSION, null, false, null));

        DatasetResponse adminResponse = DatasetResponse.from(
                sqlDataset, fields, "Main PG", DatabaseKind.POSTGRESQL, "Admin", Role.ADMIN);
        assertThat(adminResponse.sql()).isEqualTo(SAMPLE_SQL);
        assertThat(adminResponse.toString())
                .doesNotContain(SENTINEL_LITERAL)
                .doesNotContain("SELECT")
                .contains("DatasetResponse[")
                .contains("id=42")
                .contains("name=Orders SQL")
                .contains("datasourceName=Main PG")
                .contains("sqlLength=" + SAMPLE_SQL.length())
                .contains("ownerName=Admin");

        // US-33: ADMIN JSON serialization must still carry the full sql via record accessor.
        JsonNode adminJson = JSON.readTree(JSON.writeValueAsString(adminResponse));
        assertThat(adminJson.get("sql").asString()).isEqualTo(SAMPLE_SQL);

        // EDITOR receives null sql (omitted from JSON) and sqlLength=null in toString().
        DatasetResponse editorResponse = DatasetResponse.from(
                sqlDataset, fields, "Main PG", DatabaseKind.POSTGRESQL, "Admin", Role.EDITOR);
        assertThat(editorResponse.sql()).isNull();
        assertThat(editorResponse.toString())
                .doesNotContain(SENTINEL_LITERAL)
                .contains("sqlLength=null");
        JsonNode editorJson = JSON.readTree(JSON.writeValueAsString(editorResponse));
        assertThat(editorJson.has("sql")).isFalse();
    }
}
