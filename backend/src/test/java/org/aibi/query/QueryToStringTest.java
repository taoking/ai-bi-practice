package org.aibi.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.exec.SqlLocationContext;
import org.aibi.query.ir.Source;
import org.aibi.query.request.SqlDryRunQuery;
import org.aibi.query.request.SqlFieldInferenceQuery;
import org.aibi.query.result.InferredColumn;
import org.aibi.query.result.InferredSql;
import org.aibi.query.spec.ChartSpec;
import org.aibi.query.spec.ChartType;
import org.aibi.query.spec.ResolvedSpec;
import org.aibi.query.spec.TableMode;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.query.sql.ast.FromItem;
import org.aibi.query.sql.render.RenderedSql;
import org.aibi.query.sqlguard.SqlGuard;
import org.aibi.query.sqlguard.ValidatedSql;
import org.junit.jupiter.api.Test;

/**
 * Verifies CR-004 §4.3: every type in {@code org.aibi.query} that holds SQL text omits SQL literals and clauses
 * from {@link Object#toString()}, printing only length/count metadata while preserving non-sensitive fields.
 */
class QueryToStringTest {

    private static final String SENTINEL_LITERAL = "SECRET_CUSTOMER_PHONE_13800138000";
    private static final String SAMPLE_SQL =
            "SELECT id, region FROM \"sample\".\"sales_orders\" WHERE phone = '" + SENTINEL_LITERAL + "'";
    private static final String RAW_SQL = "  \n" + SAMPLE_SQL + "; \n";

    @Test
    void renderedSqlRedactsSqlTextAndBindValues() {
        String rendered = new RenderedSql(SAMPLE_SQL + " AND region = ?", List.of("SECRET_PARAM_VALUE")).toString();

        assertThat(rendered)
                .isEqualTo("RenderedSql[length=" + (SAMPLE_SQL.length() + " AND region = ?".length()) + ", params=1]")
                .doesNotContain(SENTINEL_LITERAL, "SELECT", "sales_orders", "SECRET_PARAM_VALUE");
    }

    @Test
    void inferredSqlRedactsNormalizedSqlAndKeepsKindAndColumnCount() {
        List<InferredColumn> cols = List.of(
                new InferredColumn("id", 1, "int4", DataType.INTEGER, false),
                new InferredColumn("region", 2, "varchar", DataType.STRING, false));
        InferredSql inferred = new InferredSql(SAMPLE_SQL, DatabaseKind.POSTGRESQL, cols);

        assertThat(inferred.toString())
                .isEqualTo("InferredSql[kind=POSTGRESQL, sqlLength=" + SAMPLE_SQL.length() + ", columns=2]")
                .doesNotContain(SENTINEL_LITERAL, "SELECT", "sales_orders");
    }

    @Test
    void sqlDryRunAndFieldInferenceQueriesRedactSqlAndKeepDatasourceId() {
        SqlDryRunQuery dryRun = new SqlDryRunQuery(7L, SAMPLE_SQL);
        assertThat(dryRun.toString())
                .isEqualTo("SqlDryRunQuery[datasourceId=7, sqlLength=" + SAMPLE_SQL.length() + "]")
                .doesNotContain(SENTINEL_LITERAL, "SELECT", "sales_orders");

        SqlFieldInferenceQuery inference = new SqlFieldInferenceQuery(9L, SAMPLE_SQL);
        assertThat(inference.toString())
                .isEqualTo("SqlFieldInferenceQuery[datasourceId=9, sqlLength=" + SAMPLE_SQL.length() + "]")
                .doesNotContain(SENTINEL_LITERAL, "SELECT", "sales_orders");
    }

    @Test
    void sqlLocationContextRedactsRawAndTrimmedSqlAndKeepsOffset() {
        String wrapped = "SELECT * FROM (" + SAMPLE_SQL + ") AS \"t\" LIMIT 101";
        SqlLocationContext ctx = SqlLocationContext.forWrapped(RAW_SQL, SAMPLE_SQL, wrapped);
        assertThat(ctx).isNotNull();

        assertThat(ctx.toString())
                .isEqualTo("SqlLocationContext[rawSqlLength=" + RAW_SQL.length()
                        + ", trimmedSqlLength=" + SAMPLE_SQL.length()
                        + ", subqueryStartInWrapped=" + wrapped.indexOf(SAMPLE_SQL) + "]")
                .doesNotContain(SENTINEL_LITERAL, "SELECT", "sales_orders");
    }

    @Test
    void datasetLookupDatasetRedactsSqlAndHandlesNullAndWrappers() {
        DatasetLookup.Field idField = new DatasetLookup.Field(
                10L, "id", 1, DataType.INTEGER, false, "ID", FieldRole.DIMENSION, null, false);
        DatasetLookup.Dataset sqlDataset = new DatasetLookup.Dataset(
                42L, 7L, DatasetKind.SQL, null, null, SAMPLE_SQL, List.of(idField));

        assertThat(sqlDataset.toString())
                .contains("Dataset[id=42", "datasourceId=7", "kind=SQL",
                        "sqlLength=" + SAMPLE_SQL.length(), "columnName=id")
                .doesNotContain(SENTINEL_LITERAL, "SELECT", "sales_orders");

        // ResolvedSpec delegates to DatasetLookup.Dataset.toString() and must also stay redacted.
        ChartSpec.Table spec = new ChartSpec.Table(1, ChartType.TABLE, 42L, TableMode.DETAIL,
                List.of(new ChartSpec.Column(10L)), List.of(), List.of(), List.of(), List.of(), 100L, null);
        ResolvedSpec resolved = new ResolvedSpec(spec, sqlDataset, Map.of(10L, idField));
        assertThat(resolved.toString())
                .contains("sqlLength=" + SAMPLE_SQL.length())
                .doesNotContain(SENTINEL_LITERAL, "SELECT", "sales_orders");

        // TABLE dataset with null sql outputs sqlLength=null; empty SQL outputs sqlLength=0.
        DatasetLookup.Dataset tableDataset = new DatasetLookup.Dataset(
                43L, 7L, DatasetKind.TABLE, "sample", "regions", null, List.of(idField));
        assertThat(tableDataset.toString())
                .contains("kind=TABLE", "schema=sample", "table=regions", "sqlLength=null");

        DatasetLookup.Dataset emptySql = new DatasetLookup.Dataset(
                44L, 7L, DatasetKind.SQL, null, null, "", List.of(idField));
        assertThat(emptySql.toString()).contains("sqlLength=0");
    }

    @Test
    void validatedSqlAndItsIrAndAstWrappersStayRedacted() {
        ValidatedSql validated = new SqlGuard().validate(SAMPLE_SQL, DatabaseKind.POSTGRESQL);

        assertThat(validated.toString())
                .contains("kind=POSTGRESQL", "length=" + SAMPLE_SQL.length())
                .doesNotContain(SENTINEL_LITERAL, "SELECT", "sales_orders");
        assertThat(new Source.SqlDataset(validated).toString())
                .doesNotContain(SENTINEL_LITERAL, "SELECT", "sales_orders");
        assertThat(new FromItem.SubquerySource(validated, "t").toString())
                .doesNotContain(SENTINEL_LITERAL, "SELECT", "sales_orders");
    }
}
