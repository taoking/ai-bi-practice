package org.aibi.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.LongStream;

import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.error.VersionConflictException;
import org.aibi.common.reference.ReferenceRegistry;
import org.aibi.common.reference.ReferencedType;
import org.aibi.common.reference.References;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.reference.ResourceType;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceSummary;
import org.aibi.query.QueryService;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.request.SqlDryRunQuery;
import org.aibi.query.request.SqlFieldInferenceQuery;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.InferredColumn;
import org.aibi.query.result.InferredSql;
import org.aibi.query.result.QueryResult;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.FieldRole;
import org.aibi.query.sqlguard.SqlGuard;
import org.aibi.support.Violations;
import org.aibi.user.api.UserDirectory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Unit tests for {@link SqlDatasetService} (PRD US-33, US-34). */
class SqlDatasetServiceTest {

    static final Instant NOW = Instant.parse("2026-12-06T10:00:00Z");
    static final CurrentUser ADMIN = new CurrentUser(1L, Role.ADMIN);
    static final long DS_ID = 10L;
    static final long DATASET_ID = 20L;
    static final DatasourceSummary PG_SUMMARY = new DatasourceSummary(DS_ID, "Sample PG", DatabaseKind.POSTGRESQL);

    DatasetRepository repository = mock(DatasetRepository.class);
    DatasetQueries queries = mock(DatasetQueries.class);
    DatasetFieldWriter fieldWriter = mock(DatasetFieldWriter.class);
    DatasourceCatalog datasources = mock(DatasourceCatalog.class);
    UserDirectory users = mock(UserDirectory.class);
    QueryService queryService = mock(QueryService.class);
    ReferenceRegistry references = mock(ReferenceRegistry.class);
    TransactionTemplate transactions = new TransactionTemplate() {
        @Override
        public <T> T execute(TransactionCallback<T> action) {
            return action.doInTransaction(mock(TransactionStatus.class));
        }
    };
    AuditRecorder audit = mock(AuditRecorder.class);
    SqlDatasetService service;

    @BeforeEach
    void setUp() {
        when(datasources.findSummaries(List.of(DS_ID))).thenReturn(Map.of(DS_ID, PG_SUMMARY));
        when(users.findDisplayNames(any())).thenReturn(Map.of(1L, "管理员", 2L, "编辑者"));
        when(references.find(eq(ReferencedType.DATASET_FIELD), any(Long.class), any(CurrentUser.class)))
                .thenReturn(References.NONE);
        service = new SqlDatasetService(repository, queries, fieldWriter, datasources, users, queryService, references,
                transactions, Clock.fixed(NOW, ZoneOffset.UTC), audit);
    }

    @Test
    void dryRunDelegatesToQueryService() {
        QueryResult expected = new QueryResult(List.of(), List.of(), false, 100);
        when(queryService.run(new SqlDryRunQuery(DS_ID, "SELECT 1 AS a"),
                new QueryContext(1L, Role.ADMIN, QueryEntry.SQL_DRY_RUN))).thenReturn(expected);

        QueryResult actual = service.dryRun(new DatasetRequests.SqlDryRun(DS_ID, "SELECT 1 AS a"), ADMIN);

        assertThat(actual).isSameAs(expected);
        verifyNoInteractions(repository, fieldWriter);
    }

    @Test
    void createInfersColumnsAndSavesNormalizedSqlWithDefaults() {
        InferredSql inferred = new InferredSql("SELECT region, amount FROM \"sample\".\"sales_orders\"",
                DatabaseKind.POSTGRESQL, List.of(
                        new InferredColumn("region", 1, "varchar", DataType.STRING, false),
                        new InferredColumn("amount", 2, "numeric", DataType.DECIMAL, false)));
        when(queryService.inferSqlColumns(any(SqlFieldInferenceQuery.class), any())).thenReturn(inferred);
        Dataset savedRoot = new Dataset(DATASET_ID, "销售SQL", "描述", DatasetKind.SQL, DS_ID, null, null,
                inferred.normalizedSql(), 1L, 0L, NOW, NOW);
        when(repository.save(any())).thenReturn(savedRoot);
        List<DatasetField> savedFields = List.of(
                new DatasetField(101L, DATASET_ID, "region", 1, "varchar", DataType.STRING, false, "region",
                        FieldRole.DIMENSION, null, false, null),
                new DatasetField(102L, DATASET_ID, "amount", 2, "numeric", DataType.DECIMAL, false, "amount",
                        FieldRole.MEASURE, Aggregation.SUM, false, null));
        when(queries.fields(DATASET_ID)).thenReturn(savedFields);

        DatasetResponse response = service.create(
                new DatasetRequests.CreateSql("  销售SQL  ", "描述", DS_ID, " SELECT region, amount FROM \"sample\".\"sales_orders\"; "),
                ADMIN);

        assertThat(response.id()).isEqualTo(DATASET_ID);
        assertThat(response.name()).isEqualTo("销售SQL");
        assertThat(response.kind()).isEqualTo(DatasetKind.SQL);
        assertThat(response.source()).isNull();
        assertThat(response.sql()).isEqualTo(inferred.normalizedSql());
        assertThat(response.fields()).hasSize(2);
        verify(fieldWriter).insert(eq(DATASET_ID), anyList());
    }

    @Test
    void createMapsMysql1060DuplicateColumnTo400ColumnNameInvalid() {
        SQLException mysql1060 = new SQLException("Duplicate column name 'a'", "42S21", 1060);
        when(queryService.inferSqlColumns(any(), any()))
                .thenThrow(new ApiException(ErrorCode.QUERY_FAILED, "Duplicate column name 'a'", null, Map.of(), mysql1060));

        assertThatThrownBy(() -> service.create(
                new DatasetRequests.CreateSql("dup", null, DS_ID, "SELECT 1 AS a, 2 AS a"), ADMIN))
                .isInstanceOfSatisfying(ValidationFailedException.class, e -> {
                    assertThat(e.fieldErrors()).hasSize(1);
                    assertThat(e.fieldErrors().getFirst().field()).isEqualTo("sql");
                    assertThat(e.fieldErrors().getFirst().code()).isEqualTo(SqlFieldAlignment.COLUMN_NAME_INVALID);
                });
        verifyNoInteractions(repository, fieldWriter);
    }

    @Test
    void updateSqlRejectsTableDatasetWith400InvalidValue() {
        Dataset tableDs = new Dataset(DATASET_ID, "单表", null, DatasetKind.TABLE, DS_ID, "sample", "regions", null,
                1L, 0L, NOW, NOW);
        when(repository.findById(DATASET_ID)).thenReturn(Optional.of(tableDs));

        assertThatThrownBy(() -> service.updateSql(DATASET_ID, new DatasetRequests.UpdateSql("SELECT 1 AS a", 0L), ADMIN))
                .isInstanceOfSatisfying(ValidationFailedException.class, e -> {
                    assertThat(e.fieldErrors()).containsExactly(
                            new FieldErrorItem("sql", FieldErrorItem.INVALID_VALUE, SqlDatasetService.NOT_SQL_DATASET_MESSAGE));
                });
        verifyNoInteractions(queryService, fieldWriter);
    }

    @Test
    void updateSqlRejectsVersionConflictBeforeCallingQueryService() {
        Dataset sqlDs = new Dataset(DATASET_ID, "SQL", null, DatasetKind.SQL, DS_ID, null, null,
                "SELECT 1 AS a", 1L, 3L, NOW, NOW);
        when(repository.findById(DATASET_ID)).thenReturn(Optional.of(sqlDs));

        assertThatThrownBy(() -> service.updateSql(DATASET_ID, new DatasetRequests.UpdateSql("SELECT 2 AS a", 2L), ADMIN))
                .isInstanceOf(VersionConflictException.class);
        verifyNoInteractions(queryService, fieldWriter);
    }

    @Test
    void updateSqlBlocksWhenDisappearingFieldIsReferencedViaRegistry() {
        Dataset sqlDs = new Dataset(DATASET_ID, "SQL", null, DatasetKind.SQL, DS_ID, null, null,
                "SELECT region, amount FROM \"sample\".\"sales_orders\"", 1L, 0L, NOW, NOW);
        when(repository.findById(DATASET_ID)).thenReturn(Optional.of(sqlDs));
        DatasetField region = new DatasetField(101L, DATASET_ID, "region", 1, "varchar", DataType.STRING, false,
                "大区", FieldRole.DIMENSION, null, false, null);
        DatasetField amount = new DatasetField(102L, DATASET_ID, "amount", 2, "numeric", DataType.DECIMAL, false,
                "金额", FieldRole.MEASURE, Aggregation.SUM, false, null);
        when(queries.fields(DATASET_ID)).thenReturn(List.of(region, amount));
        when(queryService.inferSqlColumns(any(), any())).thenReturn(new InferredSql(
                "SELECT region FROM \"sample\".\"sales_orders\"", DatabaseKind.POSTGRESQL,
                List.of(new InferredColumn("region", 1, "varchar", DataType.STRING, false))));
        ResourceRef chartRef = new ResourceRef(ResourceType.CHART, 55L, "大区销售额", 2L, "编辑者", true);
        when(references.find(ReferencedType.DATASET_FIELD, 102L, ADMIN))
                .thenReturn(new References(List.of(chartRef), 1L));

        assertThatThrownBy(() -> service.updateSql(DATASET_ID,
                new DatasetRequests.UpdateSql("SELECT region FROM \"sample\".\"sales_orders\"", 0L), ADMIN))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.DATASET_FIELD_IN_USE);
                    assertThat(e.details()).isEqualTo(new DatasetFieldInUseDetails(
                            List.of(new DatasetFieldInUseDetails.FieldRef(102L, "amount")),
                            List.of(chartRef),
                            1L));
                });
        verify(repository, never()).save(any());
        verifyNoInteractions(fieldWriter);
        verify(references, never()).countDistinctFieldReferrers(anyList());
    }

    @Test
    void updateSqlPassesViewerToReferenceRegistryAndPreservesMaskedRefsAndOrder() {
        CurrentUser editor = new CurrentUser(2L, Role.EDITOR);
        Dataset sqlDs = new Dataset(DATASET_ID, "SQL", null, DatasetKind.SQL, DS_ID, null, null,
                "SELECT region, amount FROM \"sample\".\"sales_orders\"", 1L, 0L, NOW, NOW);
        when(repository.findById(DATASET_ID)).thenReturn(Optional.of(sqlDs));
        DatasetField region = new DatasetField(101L, DATASET_ID, "region", 1, "varchar", DataType.STRING, false,
                "大区", FieldRole.DIMENSION, null, false, null);
        DatasetField amount = new DatasetField(102L, DATASET_ID, "amount", 2, "numeric", DataType.DECIMAL, false,
                "金额", FieldRole.MEASURE, Aggregation.SUM, false, null);
        when(queries.fields(DATASET_ID)).thenReturn(List.of(region, amount));
        when(queryService.inferSqlColumns(any(), any())).thenReturn(new InferredSql(
                "SELECT 1 AS x", DatabaseKind.POSTGRESQL,
                List.of(new InferredColumn("x", 1, "int4", DataType.INTEGER, false))));

        ResourceRef chartRef = new ResourceRef(ResourceType.CHART, 55L, "大区销售额", 3L, "另一编辑者", true);
        ResourceRef maskedReport = new ResourceRef(ResourceType.REPORT, 60L, "（无权查看的报表）", 3L, "另一编辑者", false);
        ResourceRef publishedReport = new ResourceRef(ResourceType.REPORT, 61L, "公开月报", 3L, "另一编辑者", true);
        when(references.find(ReferencedType.DATASET_FIELD, 101L, editor))
                .thenReturn(new References(List.of(publishedReport, maskedReport), 2L));
        when(references.find(ReferencedType.DATASET_FIELD, 102L, editor))
                .thenReturn(new References(List.of(chartRef, maskedReport), 2L));

        assertThatThrownBy(() -> service.updateSql(DATASET_ID,
                new DatasetRequests.UpdateSql("SELECT 1 AS x", 0L), editor))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.DATASET_FIELD_IN_USE);
                    assertThat(e.details()).isEqualTo(new DatasetFieldInUseDetails(
                            List.of(new DatasetFieldInUseDetails.FieldRef(101L, "region"),
                                    new DatasetFieldInUseDetails.FieldRef(102L, "amount")),
                            List.of(chartRef, maskedReport, publishedReport),
                            3L));
                });
        verify(references).find(ReferencedType.DATASET_FIELD, 101L, editor);
        verify(references).find(ReferencedType.DATASET_FIELD, 102L, editor);
        verify(repository, never()).save(any());
        verifyNoInteractions(fieldWriter, audit);
    }

    @ParameterizedTest
    @CsvSource({"50, 0, 50", "51, 51, 51", "51, 49, 50"})
    void updateSqlCountsSharedReferrersOnceAcrossDisappearingFields(
            long perFieldTotal, long distinctTotal, long expectedTotal) {
        Dataset sqlDs = new Dataset(DATASET_ID, "SQL", null, DatasetKind.SQL, DS_ID, null, null,
                "SELECT region, amount FROM \"sample\".\"sales_orders\"", 1L, 0L, NOW, NOW);
        when(repository.findById(DATASET_ID)).thenReturn(Optional.of(sqlDs));
        DatasetField region = new DatasetField(101L, DATASET_ID, "region", 1, "varchar", DataType.STRING, false,
                "大区", FieldRole.DIMENSION, null, false, null);
        DatasetField amount = new DatasetField(102L, DATASET_ID, "amount", 2, "numeric", DataType.DECIMAL, false,
                "金额", FieldRole.MEASURE, Aggregation.SUM, false, null);
        when(queries.fields(DATASET_ID)).thenReturn(List.of(region, amount));
        when(queryService.inferSqlColumns(any(), any())).thenReturn(new InferredSql(
                "SELECT 1 AS x", DatabaseKind.POSTGRESQL,
                List.of(new InferredColumn("x", 1, "int4", DataType.INTEGER, false))));

        // Both fields share their complete referrer set, including anything beyond the limit.
        List<ResourceRef> fiftyCharts = LongStream.rangeClosed(1, 50)
                .mapToObj(i -> new ResourceRef(ResourceType.CHART, i, "图表" + i, 2L, "编辑者", true))
                .toList();
        References shared = new References(fiftyCharts, perFieldTotal);
        when(references.find(ReferencedType.DATASET_FIELD, 101L, ADMIN)).thenReturn(shared);
        when(references.find(ReferencedType.DATASET_FIELD, 102L, ADMIN)).thenReturn(shared);
        List<Long> fieldIds = List.of(101L, 102L);
        if (perFieldTotal > ReferenceRegistry.LIMIT) {
            when(references.countDistinctFieldReferrers(fieldIds)).thenReturn(distinctTotal);
        }

        assertThatThrownBy(() -> service.updateSql(DATASET_ID,
                new DatasetRequests.UpdateSql("SELECT 1 AS x", 0L), ADMIN))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.DATASET_FIELD_IN_USE);
                    assertThat(e.details()).isInstanceOfSatisfying(DatasetFieldInUseDetails.class, details -> {
                        assertThat(details.fields()).containsExactly(
                                new DatasetFieldInUseDetails.FieldRef(101L, "region"),
                                new DatasetFieldInUseDetails.FieldRef(102L, "amount"));
                        assertThat(details.references()).containsExactlyElementsOf(fiftyCharts);
                        assertThat(details.total()).isEqualTo(expectedTotal);
                    });
                });
        if (perFieldTotal > ReferenceRegistry.LIMIT) {
            verify(references).countDistinctFieldReferrers(fieldIds);
        } else {
            verify(references, never()).countDistinctFieldReferrers(anyList());
        }
        verify(repository, never()).save(any());
        verifyNoInteractions(fieldWriter);
    }

    @ParameterizedTest
    @ValueSource(strings = {"fk_chart_field_usage_field_id", "fk_dashboard_filter_usage_field",
        "fk_report_field_usage_field"})
    void updateSqlTranslatesForeignKeyViolationOnDeleteToDatasetFieldInUse(String constraint) {
        Dataset sqlDs = new Dataset(DATASET_ID, "SQL", null, DatasetKind.SQL, DS_ID, null, null,
                "SELECT region, amount FROM \"sample\".\"sales_orders\"", 1L, 0L, NOW, NOW);
        when(repository.findById(DATASET_ID)).thenReturn(Optional.of(sqlDs));
        DatasetField region = new DatasetField(101L, DATASET_ID, "region", 1, "varchar", DataType.STRING, false,
                "大区", FieldRole.DIMENSION, null, false, null);
        DatasetField amount = new DatasetField(102L, DATASET_ID, "amount", 2, "numeric", DataType.DECIMAL, false,
                "金额", FieldRole.MEASURE, Aggregation.SUM, false, null);
        when(queries.fields(DATASET_ID)).thenReturn(List.of(region, amount));
        when(queryService.inferSqlColumns(any(), any())).thenReturn(new InferredSql(
                "SELECT region FROM \"sample\".\"sales_orders\"", DatabaseKind.POSTGRESQL,
                List.of(new InferredColumn("region", 1, "varchar", DataType.STRING, false))));
        when(repository.save(any())).thenReturn(sqlDs.withSql("SELECT region FROM \"sample\".\"sales_orders\"", 1L, NOW));

        ServerErrorMessage msg = new ServerErrorMessage(
                "SERROR\0C23001\0Mupdate or delete on table \"dataset_field\" violates foreign key constraint\0n"
                        + constraint + "\0");
        doThrow(new DataIntegrityViolationException("fk", new PSQLException(msg)))
                .when(fieldWriter).deleteByIds(DATASET_ID, List.of(102L));

        assertThatThrownBy(() -> service.updateSql(DATASET_ID,
                new DatasetRequests.UpdateSql("SELECT region FROM \"sample\".\"sales_orders\"", 0L), ADMIN))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.DATASET_FIELD_IN_USE);
                    assertThat(e.details()).isEqualTo(new DatasetFieldInUseDetails(
                            List.of(new DatasetFieldInUseDetails.FieldRef(102L, "amount")), List.of(), 0L));
                });
        verifyNoInteractions(audit);
    }

    /** A constraint violation of the audit insert must not be reported as a problem of the request (架构 §2.13.2). */
    @ParameterizedTest
    @ValueSource(strings = {"fk_dataset_owner_id", "fk_dataset_datasource_id", "fk_chart_field_usage_field_id"})
    void integrityViolationsOfTheAuditInsertAreNotTranslated(String constraint) {
        Dataset stored = new Dataset(DATASET_ID, "SQL", null, DatasetKind.SQL, DS_ID, null, null, "SELECT 1 AS a", 1L,
                0L, NOW, NOW);
        when(repository.findById(DATASET_ID)).thenReturn(Optional.of(stored));
        when(repository.save(any())).thenReturn(stored);
        // "a" disappears, so the block that translates violations of the field delete is passed as well.
        when(queries.fields(DATASET_ID)).thenReturn(List.of(new DatasetField(101L, DATASET_ID, "a", 1, "int4",
                DataType.INTEGER, false, "a", FieldRole.MEASURE, Aggregation.SUM, false, null)));
        when(queryService.inferSqlColumns(any(), any())).thenReturn(new InferredSql("SELECT 2 AS b",
                DatabaseKind.POSTGRESQL, List.of(new InferredColumn("b", 1, "int4", DataType.INTEGER, false))));
        DataIntegrityViolationException violation = Violations.foreignKey(constraint);
        doThrow(violation).when(audit).record(any());

        assertThatThrownBy(() -> service.create(
                new DatasetRequests.CreateSql("SQL", null, DS_ID, "SELECT 2 AS b"), ADMIN)).isSameAs(violation);
        assertThatThrownBy(() -> service.updateSql(DATASET_ID,
                new DatasetRequests.UpdateSql("SELECT 2 AS b", 0L), ADMIN)).isSameAs(violation);
        verify(fieldWriter).deleteByIds(DATASET_ID, List.of(101L));
    }

    @Test
    void sqlDatasetRequestsValidationAndResponseJsonShapeMatchOpenApi() {
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();
        assertThat(validator.validate(new DatasetRequests.CreateSql("ok", null, 1L, "SELECT 1 AS a"))).isEmpty();
        assertThat(validator.validate(new DatasetRequests.CreateSql("  ", null, 1L, "SELECT 1 AS a"))).isNotEmpty();
        assertThat(validator.validate(new DatasetRequests.CreateSql("ok", null, 0L, "SELECT 1 AS a"))).isNotEmpty();
        assertThat(validator.validate(new DatasetRequests.CreateSql("ok", null, 1L, ""))).isNotEmpty();
        assertThat(validator.validate(new DatasetRequests.SqlDryRun(1L, "SELECT 1 AS a"))).isEmpty();
        assertThat(validator.validate(new DatasetRequests.SqlDryRun(null, ""))).hasSize(2);
        assertThat(validator.validate(new DatasetRequests.UpdateSql("SELECT 1 AS a", 0L))).isEmpty();
        assertThat(validator.validate(new DatasetRequests.UpdateSql("SELECT 1 AS a", -1L))).isNotEmpty();

        JsonMapper json = JsonMapper.builder().build();
        DatasetFieldInUseDetails details = new DatasetFieldInUseDetails(
                List.of(new DatasetFieldInUseDetails.FieldRef(102L, "amount")),
                List.of(new ResourceRef(ResourceType.CHART, 55L, "销售额", 2L, "编辑者", true)),
                1L);
        JsonNode detailsNode = json.valueToTree(details);
        assertThat(detailsNode.at("/fields/0/fieldId").asLong()).isEqualTo(102L);
        assertThat(detailsNode.at("/fields/0/columnName").asString()).isEqualTo("amount");
        assertThat(detailsNode.at("/references/0/type").asString()).isEqualTo("CHART");
        assertThat(detailsNode.at("/references/0/id").asLong()).isEqualTo(55L);
        assertThat(detailsNode.at("/references/0/accessible").asBoolean()).isTrue();
        assertThat(detailsNode.get("total").asLong()).isEqualTo(1L);

        Dataset sqlDs = new Dataset(DATASET_ID, "SQL", null, DatasetKind.SQL, DS_ID, null, null,
                "SELECT 1 AS a", 1L, 0L, NOW, NOW);
        JsonNode adminJson = json.valueToTree(DatasetResponse.from(sqlDs, List.of(), "PG", DatabaseKind.POSTGRESQL,
                "管理员", Role.ADMIN));
        JsonNode editorJson = json.valueToTree(DatasetResponse.from(sqlDs, List.of(), "PG", DatabaseKind.POSTGRESQL,
                "管理员", Role.EDITOR));
        assertThat(adminJson.get("sql").asString()).isEqualTo("SELECT 1 AS a");
        assertThat(adminJson.get("source").isNull()).isTrue();
        assertThat(editorJson.has("sql")).isFalse();
    }

    @Test
    void allIntegrationTestQueriesPassSqlGuard() {
        SqlGuard guard = new SqlGuard();
        for (String pgSql : List.of(
                "SELECT order_id, region, amount, order_date, paid_at, is_paid FROM \"sample\".\"sales_orders\";",
                "SELECT p.product_code, p.unit_price, p.is_active, p.launched_on, p.spec_json, o.order_id, o.order_time, o.paid_at FROM \"sample\".\"products\" p JOIN \"sample\".\"sales_orders\" o ON p.product_code = o.product_code;",
                "SELECT region AS x, channel AS x FROM \"sample\".\"sales_orders\"",
                "SELECT region AS \"   \" FROM \"sample\".\"sales_orders\"",
                "SELECT 1 + 1 FROM \"sample\".\"regions\"",
                "SELECT region, CAST(quantity AS varchar) AS quantity, amount, category FROM \"sample\".\"sales_orders\"",
                "SELECT region, channel, amount, order_date FROM \"sample\".\"sales_orders\" WHERE amount > 0",
                "SELECT region_name FROM \"sample\".\"regions\"",
                "SELECT inserted FROM \"sample\".\"t181_writing_view\"",
                "SELECT product_code, lower(product_name) AS lower_name FROM \"sample\".\"products\" WHERE product_code = 'P002'")) {
            assertThat(guard.validate(pgSql, DatabaseKind.POSTGRESQL).sql()).isNotBlank();
        }
        for (String mysqlSql : List.of(
                "SELECT order_id, region, amount, order_date, paid_at, is_paid FROM `sample`.`sales_orders`;",
                "SELECT p.product_code, p.unit_price, p.is_active, p.launched_on, p.spec_json, o.order_id, o.order_time, o.paid_at FROM `sample`.`products` p JOIN `sample`.`sales_orders` o ON p.product_code = o.product_code;",
                "SELECT region AS x, channel AS x FROM `sample`.`sales_orders`",
                "SELECT region AS `   ` FROM `sample`.`sales_orders`",
                "SELECT region, CAST(quantity AS CHAR) AS quantity, amount, category FROM `sample`.`sales_orders`",
                "SELECT region, channel, amount, order_date FROM `sample`.`sales_orders` WHERE amount > 0",
                "SELECT inserted FROM `sample`.`t181_writing_view`")) {
            assertThat(guard.validate(mysqlSql, DatabaseKind.MYSQL).sql()).isNotBlank();
        }
    }
}
