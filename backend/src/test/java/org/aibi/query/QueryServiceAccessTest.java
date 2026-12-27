package org.aibi.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceAccess;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.api.SourceMetadata;
import org.aibi.query.exec.ExecutionResult;
import org.aibi.query.exec.PivotRows;
import org.aibi.query.exec.QueryExecutor;
import org.aibi.query.exec.ReportProgress;
import org.aibi.query.exec.ReportSource;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.Source;
import org.aibi.query.plan.AstSqlGenerator;
import org.aibi.query.policy.NoopQueryPolicy;
import org.aibi.query.policy.QueryPolicy;
import org.aibi.query.request.ChartQuery;
import org.aibi.query.request.DatasetPreviewQuery;
import org.aibi.query.request.FieldValuesQuery;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.request.ReportSourcesQuery;
import org.aibi.query.request.SqlDryRunQuery;
import org.aibi.query.request.SqlFieldInferenceQuery;
import org.aibi.query.request.TablePreviewQuery;
import org.aibi.query.result.ReportRows;
import org.aibi.query.spec.ChartSpecErrorReason;
import org.aibi.query.spec.ChartSpecParser;
import org.aibi.query.spec.ChartType;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spec.SpecError;
import org.aibi.query.spec.SpecValidator;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.query.sql.SqlGenerator;
import org.aibi.query.sqlguard.SqlGuard;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The right to use a datasource in {@code QueryService} (PRD US-95, 架构 §2.14.3): what needs it, when it is asked for,
 * and what a published chart tells an EDITOR without it. {@code QueryAccessIT} does the same over HTTP.
 */
@ExtendWith(OutputCaptureExtension.class)
class QueryServiceAccessTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final long DATASOURCE = 42;
    private static final long TABLE_DATASET = 98;
    private static final long SQL_DATASET = 99;
    private static final long HIDDEN_DATASET = 97;
    private static final long NO_DATASET = 96;
    private static final long NO_FIELD = 555;
    private static final String BROKEN_SQL = "SELECT FROM WHERE";
    private static final CurrentUser EDITOR = new CurrentUser(7, Role.EDITOR);

    DatasourceCatalog catalog = mock(DatasourceCatalog.class);
    /** Refuses everybody unless told otherwise. */
    DatasourceAccess access = mock(DatasourceAccess.class);
    QueryPolicy policy = spy(new NoopQueryPolicy());
    SqlGenerator generator = spy(new AstSqlGenerator());
    QueryExecutor executor = mock(QueryExecutor.class);
    SourceMetadata metadata = mock(SourceMetadata.class);
    DatasetLookup datasets = mock(DatasetLookup.class);
    SqlGuard sqlGuard = spy(new SqlGuard());
    QueryService service;

    @BeforeEach
    void setUp() {
        when(catalog.find(DATASOURCE)).thenReturn(Optional.of(new DatasourceHandle(DATASOURCE, DatabaseKind.POSTGRESQL,
                ZoneId.of("UTC"), new ConnectionIdentity("db.example", 5432, "sample", "bi_reader"))));
        when(datasets.find(TABLE_DATASET)).thenReturn(Optional.of(new DatasetLookup.Dataset(TABLE_DATASET, DATASOURCE,
                DatasetKind.TABLE, "sample", "orders", null, fields(false))));
        when(datasets.find(HIDDEN_DATASET)).thenReturn(Optional.of(new DatasetLookup.Dataset(HIDDEN_DATASET, DATASOURCE,
                DatasetKind.TABLE, "sample", "orders", null, fields(true))));
        storeSql("SELECT region, amount FROM \"sample\".\"orders\"");
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(), false));
        when(executor.executePivot(any(), any(), any(), any(), any(), any()))
                .thenReturn(new PivotRows(List.of(), false, List.of()));
        when(executor.executeReport(any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            List<ReportSource> sources = call.getArgument(1);
            ReportProgress progress = call.getArgument(5);
            ReportRows rows = new ReportRows(List.of(), Map.of());
            for (int i = 0; i < sources.size(); i++) {
                progress.running(i, List.of(i), sources.get(i).statements().getFirst().sql());
                progress.read(i, rows);
            }
            return Collections.nCopies(sources.size(), rows);
        });
        service = new QueryService(catalog, access, policy, generator, executor, new QueryProperties(17, 10000, 1000),
                metadata, datasets, sqlGuard);
    }

    private static List<DatasetLookup.Field> fields(boolean hidden) {
        return List.of(
                new DatasetLookup.Field(102, "region", 1, DataType.STRING, false, "region", FieldRole.DIMENSION, null,
                        hidden),
                new DatasetLookup.Field(103, "amount", 2, DataType.DECIMAL, false, "amount", FieldRole.DIMENSION, null,
                        hidden));
    }

    private void storeSql(String sql) {
        when(datasets.find(SQL_DATASET)).thenReturn(Optional.of(new DatasetLookup.Dataset(SQL_DATASET, DATASOURCE,
                DatasetKind.SQL, null, null, sql, fields(false))));
    }

    private void grant() {
        when(access.canUse(EDITOR, DATASOURCE)).thenReturn(true);
    }

    private static QueryContext ctx(Role role, QueryEntry entry) {
        return new QueryContext(7, role, entry);
    }

    private static JsonNode spec(String chartType, long datasetId, long dimension) {
        return JSON.readTree("""
                {"specVersion": 1, "datasetId": %d, "chartType": "%s", "dimensions": [{"fieldId": %d}],
                 "measures": [{"fieldId": 103, "aggregation": "SUM"}]}
                """.formatted(datasetId, chartType, dimension));
    }

    private static ChartQuery chart(QueryEntry entry, long datasetId, long dimension) {
        return new ChartQuery(entry, spec("BAR", datasetId, dimension), List.of());
    }

    private static ReportQuery report(QueryEntry entry, long datasetId) {
        return new ReportQuery(entry, datasetId, List.of(),
                List.of(new ReportQuery.Group("a3", 102, null, SortDirection.ASC)),
                List.of(new ReportQuery.Aggregates(List.of("a3"), List.of())), false);
    }

    private static List<String> lines(CapturedOutput output, String event) {
        return output.getAll().lines().filter(l -> l.contains(event)).toList();
    }

    // ---- which entries need it -----------------------------------------------------------------

    @ParameterizedTest
    @CsvSource({ "CHART_PREVIEW, GRANT_REQUIRED", "CHART_DATA, PUBLISHED", "DASHBOARD_CHART_DATA, PUBLISHED",
            "CHART_EXPORT, PUBLISHED", "DASHBOARD_CHART_EXPORT, PUBLISHED",
            "DATASET_PREVIEW, GRANT_REQUIRED", "TABLE_PREVIEW, GRANT_REQUIRED", "FIELD_VALUES, GRANT_REQUIRED",
            "DASHBOARD_FILTER_VALUES, PUBLISHED", "SQL_DRY_RUN, GRANT_REQUIRED", "SQL_FIELD_INFERENCE, GRANT_REQUIRED",
            "REPORT_PREVIEW, GRANT_REQUIRED", "REPORT_DATA, PUBLISHED", "REPORT_EXPORT, PUBLISHED",
            "REPORT_PARAMETER_VALUES, PUBLISHED" })
    void onlyRunningWhatIsPublishedNeedsNoGrant(QueryEntry entry, AccessRule rule) {
        assertThat(AccessRule.toRun(entry)).isEqualTo(rule);
    }

    // ---- refused, before anything about the content --------------------------------------------

    /**
     * Requests that need the right. Each also has something wrong with its content, which {@code late} is the answer to:
     * without the right, the user must not get to know it.
     */
    enum Guarded {
        TABLE_PREVIEW(QueryEntry.TABLE_PREVIEW, ErrorCode.NOT_FOUND) {
            @Override
            void send(QueryService service) {
                service.run(new TablePreviewQuery(DATASOURCE, "sample", "no_such_table"), editor());
            }
        },
        /** Nothing to select: an empty result, without a query. */
        DATASET_PREVIEW_ALL_HIDDEN(QueryEntry.DATASET_PREVIEW, null) {
            @Override
            void send(QueryService service) {
                service.run(new DatasetPreviewQuery(HIDDEN_DATASET), editor());
            }
        },
        DATASET_PREVIEW_BROKEN_SQL(QueryEntry.DATASET_PREVIEW, ErrorCode.SQL_PARSE_ERROR) {
            @Override
            void send(QueryService service) {
                service.run(new DatasetPreviewQuery(SQL_DATASET), editor());
            }
        },
        RUN_FIELD_VALUES(QueryEntry.FIELD_VALUES, ErrorCode.NOT_FOUND) {
            @Override
            void send(QueryService service) {
                service.run(FieldValuesQuery.dataset(TABLE_DATASET, NO_FIELD, null), editor());
            }
        },
        LIST_FIELD_VALUES(QueryEntry.FIELD_VALUES, ErrorCode.NOT_FOUND) {
            @Override
            void send(QueryService service) {
                service.listFieldValues(FieldValuesQuery.dataset(TABLE_DATASET, NO_FIELD, null), editor());
            }
        },
        CHART_PREVIEW(QueryEntry.CHART_PREVIEW, ErrorCode.CHART_SPEC_INVALID) {
            @Override
            void send(QueryService service) {
                service.run(chart(entry, TABLE_DATASET, NO_FIELD), editor());
            }
        },
        SQL_DRY_RUN(QueryEntry.SQL_DRY_RUN, ErrorCode.SQL_PARSE_ERROR) {
            @Override
            void send(QueryService service) {
                service.run(new SqlDryRunQuery(DATASOURCE, BROKEN_SQL), editor());
            }
        },
        RUN_SQL_FIELD_INFERENCE(QueryEntry.SQL_FIELD_INFERENCE, ErrorCode.SQL_PARSE_ERROR) {
            @Override
            void send(QueryService service) {
                service.run(new SqlFieldInferenceQuery(DATASOURCE, BROKEN_SQL), editor());
            }
        },
        INFER_SQL_COLUMNS(QueryEntry.SQL_FIELD_INFERENCE, ErrorCode.SQL_PARSE_ERROR) {
            @Override
            void send(QueryService service) {
                service.inferSqlColumns(new SqlFieldInferenceQuery(DATASOURCE, BROKEN_SQL), editor());
            }
        },
        PREVIEW_SQL(QueryEntry.CHART_PREVIEW, ErrorCode.CHART_SPEC_INVALID) {
            @Override
            void send(QueryService service) {
                service.generateSql(chart(entry, TABLE_DATASET, NO_FIELD), editor());
            }
        },
        /** Published, but the SQL is not. */
        SAVED_CHART_SQL(QueryEntry.CHART_DATA, ErrorCode.CHART_SPEC_INVALID) {
            @Override
            void send(QueryService service) {
                service.generateSql(chart(entry, TABLE_DATASET, NO_FIELD), editor());
            }
        },
        DASHBOARD_CHART_SQL(QueryEntry.DASHBOARD_CHART_DATA, ErrorCode.CHART_SPEC_INVALID) {
            @Override
            void send(QueryService service) {
                service.generateSql(chart(entry, TABLE_DATASET, NO_FIELD), editor());
            }
        },
        /** Its kind is something about the dataset too. */
        SQL_OF_A_SQL_DATASET(QueryEntry.CHART_DATA, ErrorCode.FORBIDDEN) {
            @Override
            void send(QueryService service) {
                service.generateSql(chart(entry, SQL_DATASET, 102), editor());
            }
        },
        REPORT_PREVIEW(QueryEntry.REPORT_PREVIEW, ErrorCode.SQL_PARSE_ERROR) {
            @Override
            void send(QueryService service) {
                service.runReport(report(entry, SQL_DATASET), editor());
            }
        },
        REPORT_PREVIEW_PARAMETER_VALUES(QueryEntry.REPORT_PREVIEW, ErrorCode.NOT_FOUND) {
            @Override
            void send(QueryService service) {
                service.listFieldValues(FieldValuesQuery.reportParameter(entry, TABLE_DATASET, NO_FIELD, null, false),
                        QueryContext.ofReport(EDITOR.id(), Role.EDITOR, entry, 9L));
            }
        },
        SAVING_A_CHART(null, ErrorCode.CHART_SPEC_INVALID) {
            @Override
            void send(QueryService service) {
                service.validateSpec(spec("BAR", TABLE_DATASET, NO_FIELD), EDITOR);
            }
        };

        final QueryEntry entry;
        final ErrorCode late;

        Guarded(QueryEntry entry, ErrorCode late) {
            this.entry = entry;
            this.late = late;
        }

        abstract void send(QueryService service);

        QueryContext editor() {
            return ctx(Role.EDITOR, entry);
        }
    }

    @ParameterizedTest
    @EnumSource(Guarded.class)
    void withoutAGrantItIsRefusedBeforeTheContentIsLookedAt(Guarded request, CapturedOutput output) {
        storeSql(BROKEN_SQL);

        ApiException e = catchThrowableOfType(ApiException.class, () -> request.send(service));

        assertThat(e.code()).isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED);
        assertThat(e.getMessage()).isEqualTo("你没有这个数据源的使用授权，请联系管理员");
        assertThat(e.details()).isNull();
        verify(access, times(1)).canUse(EDITOR, DATASOURCE);
        verifyNoMoreInteractions(access);
        verifyNoInteractions(metadata, sqlGuard, policy, generator, executor);
        // The message ends there; in a full run the line goes on as JSON (another test has started the application).
        assertThat(lines(output, "datasource.access_denied")).singleElement().asString().containsPattern(
                "datasource\\.access_denied datasourceId=42 entry=" + (request.entry == null ? "-" : request.entry)
                        + "(\"|$)");
        assertThat(output.getAll()).doesNotContain("query.failed", "query.executed", "query.sql_viewed");
    }

    /** The counterpart: what the refused user was not told. */
    @ParameterizedTest
    @EnumSource(Guarded.class)
    void withAGrantTheContentIsLookedAt(Guarded request, CapturedOutput output) {
        storeSql(BROKEN_SQL);
        grant();

        if (request.late == null) {
            assertThatCode(() -> request.send(service)).doesNotThrowAnyException();
        } else {
            assertThat(catchThrowableOfType(ApiException.class, () -> request.send(service)).code())
                    .isEqualTo(request.late);
        }

        verify(access, times(1)).canUse(EDITOR, DATASOURCE);
        assertThat(output.getAll()).doesNotContain("datasource.access_denied");
    }

    /** The package-private entry has a rule as well. */
    @Test
    void anIrOfAGuardedEntryDoesNotRunWithoutAGrant() {
        QueryIr ir = new QueryIr(DATASOURCE, new Source.Table("sample", "orders"),
                new Projection.Detail(List.of(ColumnRef.of("region", DataType.STRING))), Condition.none(), List.of(), 10);

        assertThat(catchThrowableOfType(ApiException.class, () -> service.run(ir, ctx(Role.EDITOR, QueryEntry.TABLE_PREVIEW)))
                .code()).isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED);
        verifyNoInteractions(generator, executor);
    }

    // ---- what comes before the right -----------------------------------------------------------

    @Test
    void whatDoesNotExistIsNotFoundWithoutAskingForAGrant() {
        when(catalog.find(DATASOURCE)).thenReturn(Optional.empty());

        assertNotFound(NotFoundDetails.ResourceType.DATASOURCE, () -> service.run(
                new TablePreviewQuery(DATASOURCE, "sample", "orders"), ctx(Role.EDITOR, QueryEntry.TABLE_PREVIEW)));
        assertNotFound(NotFoundDetails.ResourceType.DATASET, () -> service.run(
                new DatasetPreviewQuery(NO_DATASET), ctx(Role.EDITOR, QueryEntry.DATASET_PREVIEW)));
        assertNotFound(NotFoundDetails.ResourceType.DATASET, () -> service.runReport(
                report(QueryEntry.REPORT_PREVIEW, NO_DATASET), ctx(Role.EDITOR, QueryEntry.REPORT_PREVIEW)));
        assertNotFound(NotFoundDetails.ResourceType.DATASET, () -> service.listFieldValues(
                FieldValuesQuery.dataset(NO_DATASET, 102, null), ctx(Role.EDITOR, QueryEntry.FIELD_VALUES)));
        verifyNoInteractions(access);
    }

    private static void assertNotFound(NotFoundDetails.ResourceType type, ThrowingCallable call) {
        ApiException e = catchThrowableOfType(ApiException.class, call);
        assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(((NotFoundDetails) e.details()).resourceType()).isEqualTo(type);
    }

    /** R1 to R3 depend on the request alone, and on whether the dataset exists. */
    @Test
    void anUnreadableSpecAndAMissingDatasetAre422WithoutAskingForAGrant() {
        JsonNode unknownType = spec("RADAR", TABLE_DATASET, 102);
        JsonNode missingDataset = spec("BAR", NO_DATASET, 102);
        QueryContext ctx = ctx(Role.EDITOR, QueryEntry.CHART_PREVIEW);

        assertSpecError("chartType", ChartSpecErrorReason.INVALID_STRUCTURE, unknownType, ctx);
        assertSpecError("datasetId", ChartSpecErrorReason.DATASET_NOT_FOUND, missingDataset, ctx);
        verifyNoInteractions(access);
    }

    private void assertSpecError(String path, ChartSpecErrorReason reason, JsonNode spec, QueryContext ctx) {
        for (ThrowingCallable call : List.<ThrowingCallable>of(
                () -> service.run(ChartQuery.preview(spec), ctx),
                () -> service.generateSql(ChartQuery.preview(spec), ctx),
                () -> service.validateSpec(spec, EDITOR))) {
            ApiException e = catchThrowableOfType(ApiException.class, call);
            assertThat(e.code()).isEqualTo(ErrorCode.CHART_SPEC_INVALID);
            assertThat(e.details()).isInstanceOfSatisfying(SpecError.class, error -> {
                assertThat(error.path()).isEqualTo(path);
                assertThat(error.reason()).isEqualTo(reason);
            });
        }
    }

    @Test
    void aViewerAskingForTheSqlLacksTheRoleNotTheGrant() {
        ApiException e = catchThrowableOfType(ApiException.class, () -> service.generateSql(
                chart(QueryEntry.CHART_DATA, TABLE_DATASET, 102), ctx(Role.VIEWER, QueryEntry.CHART_DATA)));

        assertThat(e.code()).isEqualTo(ErrorCode.FORBIDDEN);
        verifyNoInteractions(access, datasets);
    }

    @Test
    void savingAChartWithAGrantResolvesTheSpec() {
        grant();
        JsonNode spec = spec("BAR", TABLE_DATASET, 102);

        assertThat(service.validateSpec(spec, EDITOR)).isEqualTo(SpecValidator.validate(
                ChartSpecParser.parse(spec, EnumSet.allOf(ChartType.class)), datasets, 10000));
        verifyNoInteractions(catalog, policy, generator, executor);
    }

    // ---- several sources of a report -----------------------------------------------------------

    private void runSources(QueryEntry entry, long... datasets) {
        List<ReportSourcesQuery.SourceQuery> sources = Arrays.stream(datasets).mapToObj(
                id -> new ReportSourcesQuery.SourceQuery("s" + id, report(entry, id))).toList();
        service.runReport(new ReportSourcesQuery(sources, List.of(), service.reportTimeBudget()), ctx(Role.EDITOR, entry));
    }

    @Test
    void everySourceNeedsTheGrant(CapturedOutput output) {
        assertThatThrownBy(() -> runSources(QueryEntry.REPORT_PREVIEW, TABLE_DATASET, SQL_DATASET))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED));
        verifyNoInteractions(policy, generator, executor);

        // The second one alone: nothing is read of the first either.
        grant();
        long elsewhere = 777;
        when(datasets.find(elsewhere)).thenReturn(Optional.of(new DatasetLookup.Dataset(elsewhere, DATASOURCE + 1,
                DatasetKind.TABLE, "sample", "orders", null, fields(false))));
        assertThatThrownBy(() -> runSources(QueryEntry.REPORT_PREVIEW, TABLE_DATASET, elsewhere))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED));
        verify(access).canUse(EDITOR, DATASOURCE + 1);
        verifyNoInteractions(executor);
        assertThat(lines(output, "datasource.access_denied")).hasSize(2);

        runSources(QueryEntry.REPORT_PREVIEW, TABLE_DATASET, SQL_DATASET);
        verify(executor).executeReport(any(), any(), any(), any(), any(), any());
        verify(access, times(4)).canUse(EDITOR, DATASOURCE);
    }

    @Test
    void theSourcesOfAPublishedReportHaveTheErrorsOfAViewerWithoutTheGrant() {
        runSources(QueryEntry.REPORT_DATA, TABLE_DATASET, SQL_DATASET);

        verify(executor).executeReport(any(), argThat(sources -> sources.stream()
                .allMatch(source -> source.role() == Role.VIEWER)), any(), any(), any(), any());
    }

    // ---- published: open to all, but errors as for a VIEWER without the right ------------------

    /** What an EDITOR without the right can run. */
    enum Published {
        CHART(QueryEntry.CHART_DATA, TABLE_DATASET),
        CHART_ON_A_SQL_DATASET(QueryEntry.CHART_DATA, SQL_DATASET),
        DASHBOARD_CHART(QueryEntry.DASHBOARD_CHART_DATA, TABLE_DATASET),
        PIVOT(QueryEntry.CHART_DATA, TABLE_DATASET),
        DASHBOARD_PIVOT(QueryEntry.DASHBOARD_CHART_DATA, SQL_DATASET),
        CHART_FILE(QueryEntry.CHART_EXPORT, TABLE_DATASET),
        CHART_FILE_ON_A_SQL_DATASET(QueryEntry.CHART_EXPORT, SQL_DATASET),
        DASHBOARD_CHART_FILE(QueryEntry.DASHBOARD_CHART_EXPORT, TABLE_DATASET),
        PIVOT_FILE(QueryEntry.CHART_EXPORT, TABLE_DATASET),
        DASHBOARD_PIVOT_FILE(QueryEntry.DASHBOARD_CHART_EXPORT, SQL_DATASET),
        FILTER_VALUES(QueryEntry.DASHBOARD_FILTER_VALUES, TABLE_DATASET),
        FILTER_VALUES_OF_A_SQL_DATASET(QueryEntry.DASHBOARD_FILTER_VALUES, SQL_DATASET),
        REPORT(QueryEntry.REPORT_DATA, TABLE_DATASET),
        REPORT_ON_A_SQL_DATASET(QueryEntry.REPORT_DATA, SQL_DATASET),
        REPORT_FILE(QueryEntry.REPORT_EXPORT, TABLE_DATASET),
        REPORT_FILE_ON_A_SQL_DATASET(QueryEntry.REPORT_EXPORT, SQL_DATASET),
        REPORT_PARAMETER_VALUES(QueryEntry.REPORT_PARAMETER_VALUES, TABLE_DATASET),
        REPORT_PARAMETER_VALUES_ON_A_SQL_DATASET(QueryEntry.REPORT_PARAMETER_VALUES, SQL_DATASET);

        final QueryEntry entry;
        final long dataset;

        Published(QueryEntry entry, long dataset) {
            this.entry = entry;
            this.dataset = dataset;
        }

        boolean report() {
            return entry == QueryEntry.REPORT_DATA || entry == QueryEntry.REPORT_EXPORT;
        }

        boolean pivot() {
            return switch (this) {
                case PIVOT, DASHBOARD_PIVOT, PIVOT_FILE, DASHBOARD_PIVOT_FILE -> true;
                default -> false;
            };
        }
    }

    private void run(Published request, QueryContext ctx) {
        if (request.entry == QueryEntry.DASHBOARD_FILTER_VALUES) {
            service.listFieldValues(FieldValuesQuery.dashboardFilter(request.dataset, 102, null), ctx);
        } else if (request.entry == QueryEntry.REPORT_PARAMETER_VALUES) {
            service.listFieldValues(FieldValuesQuery.reportParameter(request.entry, request.dataset, 102, null, false),
                    ctx);
        } else if (request.report()) {
            service.runReport(report(request.entry, request.dataset), ctx);
        } else {
            service.run(new ChartQuery(request.entry, spec(request.pivot() ? "PIVOT" : "BAR", request.dataset, 102),
                    List.of()), ctx);
        }
    }

    private void verifyExecutedAs(Role errorRole, Published request) {
        if (request.pivot()) {
            verify(executor).executePivot(any(), any(), any(), eq(errorRole), any(), any());
        } else if (request.report()) {
            verify(executor).executeReport(any(), argThat(sources -> sources.getFirst().role() == errorRole), any(), any(),
                    any(), any());
        } else {
            verify(executor).execute(any(), any(), any(), anyInt(), any(), eq(errorRole), any());
        }
        verifyNoMoreInteractions(executor);
    }

    @ParameterizedTest
    @EnumSource(Published.class)
    void withoutAGrantAPublishedQueryRunsWithTheErrorsOfAViewer(Published request, CapturedOutput output) {
        QueryContext ctx = ctx(Role.EDITOR, request.entry);

        run(request, ctx);

        verifyExecutedAs(Role.VIEWER, request);
        // The error texts only: the policy decides on who is really asking.
        verify(policy, times(1)).apply(any(), eq(ctx));
        verify(access, times(1)).canUse(EDITOR, DATASOURCE);
        assertThat(lines(output, "query.executed entry=" + request.entry + " datasourceId=42")).hasSize(1);
        assertThat(output.getAll()).doesNotContain("datasource.access_denied");
    }

    @ParameterizedTest
    @EnumSource(Published.class)
    void withAGrantAnEditorKeepsTheOwnErrors(Published request) {
        grant();

        run(request, ctx(Role.EDITOR, request.entry));

        verifyExecutedAs(Role.EDITOR, request);
        verify(access, times(1)).canUse(EDITOR, DATASOURCE);
    }

    /** Their errors do not depend on a grant, so nobody asks for one. */
    @ParameterizedTest
    @EnumSource(value = Role.class, names = { "ADMIN", "VIEWER" })
    void theOtherRolesKeepTheirErrorsOnPublishedQueries(Role role) {
        run(Published.CHART, ctx(role, QueryEntry.CHART_DATA));

        verifyExecutedAs(role, Published.CHART);
        verifyNoInteractions(access);
    }
}
