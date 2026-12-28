package org.aibi.chart;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.aibi.chart.api.ChartFile;
import org.aibi.chart.api.ChartFiles;
import org.aibi.chart.api.ChartSnapshot;
import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.audit.AuditTargetType;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.persistence.IntegrityViolations;
import org.aibi.common.persistence.OptimisticLocks;
import org.aibi.common.reference.ReferenceRegistry;
import org.aibi.common.reference.ReferencedType;
import org.aibi.common.reference.ResourceInUseDetails;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.OwnedResource;
import org.aibi.common.security.OwnershipGuard;
import org.aibi.common.security.ResourceVisibility;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.dataset.api.DatasetDirectory;
import org.aibi.query.QueryService;
import org.aibi.query.request.ChartQuery;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.result.GeneratedSql;
import org.aibi.query.result.QueryResult;
import org.aibi.query.spec.ChartSpecErrorReason;
import org.aibi.query.spec.ChartType;
import org.aibi.query.spec.ResolvedSpec;
import org.aibi.query.spec.SpecError;
import org.aibi.user.api.UserDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.json.JsonMapper;

/**
 * Charts CRUD and data endpoints (PRD US-49, US-51, US-70, US-72, US-73, US-94; openapi tag {@code charts}). Roles
 * are enforced on the controller (all roles for list/get/data/export; ADMIN and EDITOR for the rest); update and delete
 * enforce ownership here (EDITOR only its own, PRD §1, 架构 §2.5.3). Before that, every endpoint of a saved chart checks
 * that the user may see it, and the list has only such charts (US-98, 架构 §2.18.1, {@link ChartAccess}). Create and
 * update also need the right to use the datasource (US-95, 架构 §2.14.2); list, get, data, export and delete do not.
 *
 * <p>Writes follow 数据模型 §1.1: validate the spec through {@link QueryService#validateSpec}, write the {@code chart}
 * aggregate root first (a versioned {@code UPDATE} on modify so conflicts stop before touching the derived table), then
 * rewrite {@code chart_field_usage} from {@link ResolvedSpec#referencedFieldIds()} in the same transaction. Integrity
 * violations are translated here by constraint name (架构 §2.5.4).
 *
 * <p>Every write also records its audit row in that transaction, so neither exists without the other (架构 §2.13.2).
 * The calls stay outside the {@code try} blocks that translate violations of the chart's own constraints.
 */
@Service
public class ChartService {

    private static final Logger log = LoggerFactory.getLogger(ChartService.class);

    static final String NOT_VISIBLE_MESSAGE = "你没有权限查看这张图表";
    static final String IN_USE_MESSAGE = "该图表正在被仪表盘引用，不能删除";
    private static final String OWNER_FOREIGN_KEY = "fk_chart_owner_id";
    private static final String DATASET_FOREIGN_KEY = "fk_chart_dataset_id";
    private static final String FIELD_USAGE_FOREIGN_KEY = "fk_chart_field_usage_field_id";
    /** What refuses deleting a chart (数据模型 §6): dashboards that place this chart in their layout (Sprint 4). */
    static final Set<String> REFERRER_FOREIGN_KEYS = Set.of("fk_dashboard_chart_chart_id");

    private final ChartRepository repository;
    private final ChartQueries queries;
    private final ChartFieldUsageWriter fieldUsageWriter;
    private final QueryService queryService;
    private final DatasetDirectory datasets;
    private final UserDirectory users;
    private final OwnershipGuard ownership;
    private final ReferenceRegistry references;
    private final Clock clock;
    private final JsonMapper json;
    private final AuditRecorder audit;
    private final ChartFiles files;
    private final TransactionTemplate transactions;

    ChartService(ChartRepository repository, ChartQueries queries, ChartFieldUsageWriter fieldUsageWriter,
            QueryService queryService, DatasetDirectory datasets, UserDirectory users, OwnershipGuard ownership,
            ReferenceRegistry references, Clock clock, JsonMapper json, AuditRecorder audit,
            ChartFiles files, TransactionTemplate transactions) {
        this.repository = repository;
        this.queries = queries;
        this.fieldUsageWriter = fieldUsageWriter;
        this.queryService = queryService;
        this.datasets = datasets;
        this.users = users;
        this.ownership = ownership;
        this.references = references;
        this.clock = clock;
        this.json = json;
        this.audit = audit;
        this.files = files;
        this.transactions = transactions;
    }

    /**
     * PRD §2.6, US-70, US-51: only the charts {@code reader} may see (US-98); {@code datasetName}, {@code ownerName}
     * and {@code visibleUserCount} cost one extra query each per page (ADR-005 rule 10).
     *
     * @param datasourceId only charts whose dataset is on this datasource, none when it has no datasets or does not
     *                     exist; {@code null} = all. The controller lets only an ADMIN use it.
     */
    @Transactional(readOnly = true)
    public PageResult<ChartResponse.Summary> list(PageQuery query, Long datasetId, ChartType chartType,
            Long datasourceId, CurrentUser reader) {
        Set<Long> onDatasource = datasourceId == null ? null : datasets.findIdsByDatasource(datasourceId);
        PageResult<ChartQueries.SummaryRow> page = queries.list(query, datasetId, chartType, onDatasource, reader);
        List<ChartQueries.SummaryRow> rows = page.items();
        Map<Long, String> owners = users.findDisplayNames(
                rows.stream().map(ChartQueries.SummaryRow::ownerId).distinct().toList());
        Map<Long, String> datasetNames = datasets.findNames(
                rows.stream().map(ChartQueries.SummaryRow::datasetId).distinct().toList());
        Map<Long, Integer> userCounts = queries.countVisibleUsers(rows.stream()
                .filter(row -> seesUserCount(row, row.visibility(), reader)).map(ChartQueries.SummaryRow::id).toList());
        return page.map(row -> ChartResponse.Summary.from(row, datasetNames.get(row.datasetId()),
                owners.get(row.ownerId()), userCounts.get(row.id())));
    }

    /**
     * openapi {@code createChart} (PRD US-51): validates spec via R1～R19 (422 {@code CHART_SPEC_INVALID}), stores the
     * normalised spec, inserts {@code chart} root and rewrites {@code chart_field_usage} in one transaction. Duplicate
     * names are allowed (PRD §2.8); users may build charts on another user's dataset, if they may use its datasource (403
     * {@code DATASOURCE_NOT_GRANTED} between R3 and R4, US-95).
     */
    @Transactional
    public ChartResponse create(ChartRequests.Create request, CurrentUser actor) {
        ResolvedSpec resolved = queryService.validateSpec(request.spec(), actor);
        ChartSpecJson normalizedSpec = normalizedSpecJson(resolved);
        Set<Long> referencedFields = resolved.referencedFieldIds();
        Instant now = now();
        Chart toSave = Chart.create(request.name().strip(), request.description(), resolved.chartType(),
                resolved.datasetId(), resolved.spec().specVersion(), normalizedSpec, actor.id(), now);
        Chart saved = saveRoot(toSave);
        replaceFieldUsage(saved.id(), referencedFields);
        recordAudit(AuditAction.CHART_CREATED, saved, Map.of());
        log.info("chart created id={} type={} datasetId={} fields={}", saved.id(), saved.chartType(),
                saved.datasetId(), referencedFields.size());
        return response(saved, actor);
    }

    /** openapi {@code getChart}: 404 → 403 not visible; all roles, includes the normalised spec. */
    @Transactional(readOnly = true)
    public ChartResponse get(long id, CurrentUser reader) {
        return response(loadVisible(id, reader, null), reader);
    }

    /**
     * openapi {@code updateChart}: 404 → 403 not visible → 403 not the owner → 403 {@code DATASOURCE_NOT_GRANTED} for the
     * dataset the chart uses now → 409 {@code VERSION_CONFLICT} → 422 {@code CHART_SPEC_INVALID}, with 403
     * {@code DATASOURCE_NOT_GRANTED} for the dataset in the spec between R3 and R4 → update root with the request's
     * version, then rewrite {@code chart_field_usage}. Both datasets are checked on every update, also when only the name changes (US-95).
     */
    @Transactional
    public ChartResponse update(long id, ChartRequests.Update request, CurrentUser actor) {
        Chart current = loadVisible(id, actor, null);
        ownership.requireCanModify(current, actor);
        // Another request may since have moved the chart to another dataset and deleted this one: then 404 DATASET, not
        // 409. Nothing is let through or changed, so there is no lock for it.
        datasets.requireUsable(actor, current.datasetId());
        OptimisticLocks.requireVersion(request.version(), current.version());
        ResolvedSpec resolved = queryService.validateSpec(request.spec(), actor);
        ChartSpecJson normalizedSpec = normalizedSpecJson(resolved);
        Set<Long> referencedFields = resolved.referencedFieldIds();
        Chart changed = current.withChanges(request.name().strip(), request.description(), resolved.chartType(),
                resolved.datasetId(), resolved.spec().specVersion(), normalizedSpec, request.version(), now());
        Chart saved = OptimisticLocks.save(() -> saveRoot(changed), () -> queries.findVersion(id),
                NotFoundDetails.ResourceType.CHART);
        replaceFieldUsage(saved.id(), referencedFields);
        recordAudit(AuditAction.CHART_UPDATED, saved, Map.of("changedFields", changedFields(current, saved)));
        log.info("chart updated id={} type={} datasetId={} fields={}", id, saved.chartType(), saved.datasetId(),
                referencedFields.size());
        return response(saved, actor);
    }

    /**
     * openapi {@code deleteChart}: 404 → 403 not visible → 403 not the owner → 409 {@code RESOURCE_IN_USE}.
     * {@code chart_field_usage} cascades automatically; dashboards referencing this chart refuse the delete (Sprint 4).
     */
    @Transactional
    public void delete(long id, CurrentUser actor) {
        // Lock before reading: delete has no version. Without it, two concurrent deletes would both succeed and leave
        // two audit rows, and the row could hold the name from before a concurrent update.
        queries.lock(id);
        Chart chart = loadVisible(id, actor, null);
        ownership.requireCanModify(chart, actor);
        references.requireUnreferenced(ReferencedType.CHART, id, actor, IN_USE_MESSAGE);
        try {
            repository.deleteById(id);
        } catch (DataIntegrityViolationException e) {
            if (IntegrityViolations.isForeignKeyViolation(e, REFERRER_FOREIGN_KEYS)) {
                throw new ApiException(ErrorCode.RESOURCE_IN_USE, IN_USE_MESSAGE, ResourceInUseDetails.UNKNOWN,
                        Map.of(), e);
            }
            throw e;
        }
        recordAudit(AuditAction.CHART_DELETED, chart, Map.of());
        log.info("chart deleted id={}", id);
    }

    /**
     * openapi {@code previewChart} (PRD US-49): ad-hoc query on an unsaved spec for ADMIN and EDITOR, without writing
     * anything to the metadata database. No {@code @Transactional} so external query execution never holds a metadb
     * connection.
     */
    public QueryResult preview(ChartRequests.Preview request, CurrentUser actor) {
        return queryService.run(ChartQuery.preview(request.spec()),
                new QueryContext(actor.id(), actor.role(), QueryEntry.CHART_PREVIEW));
    }

    /**
     * openapi {@code getChartData} (PRD US-51): executes only the chart's saved spec, for whoever may see the
     * chart in any role. Re-validates R1～R19 inside {@link QueryService} so lowered {@code BI_QUERY_MAX_ROWS} or
     * changed datasets fail cleanly with 422 {@code CHART_SPEC_INVALID}. No outer {@code @Transactional} so the metadb
     * connection is returned before querying the user datasource.
     */
    public QueryResult getData(long id, CurrentUser reader) {
        Chart chart = loadVisible(id, reader, QueryEntry.CHART_DATA);
        return queryService.run(ChartQuery.data(chart.spec().value()),
                new QueryContext(reader.id(), reader.role(), QueryEntry.CHART_DATA, id, null));
    }

    /** As for getData, no metadata transaction across the external query or file generation. */
    public ChartFile export(long id, CurrentUser reader) {
        Instant fetchedAt = clock.instant();
        Chart chart = loadVisible(id, reader, QueryEntry.CHART_EXPORT);
        ChartSnapshot snapshot = new ChartSnapshot(id, chart.name(), chart.chartType(), chart.datasetId(),
                chart.visibility(), chart.ownerId(), chart.spec().value());
        QueryResult result = queryService.run(ChartQuery.export(snapshot.spec()),
                new QueryContext(reader.id(), reader.role(), QueryEntry.CHART_EXPORT, id, null));
        ChartFile file = files.write(snapshot, result, fetchedAt, List.of());
        transactions.executeWithoutResult(status -> recordAudit(AuditAction.CHART_EXPORTED, chart,
                Map.of("rowCount", file.rowCount(), "columnCount", file.columnCount(),
                        "truncated", result.truncated(), "fileBytes", file.content().length)));
        return file;
    }

    /**
     * openapi {@code previewChartSql} (PRD US-94): the SQL {@link #preview} would execute. Who may see it is decided in
     * {@link QueryService#generateSql}, which neither connects to the datasource nor writes anything.
     */
    public GeneratedSql previewSql(ChartRequests.Preview request, CurrentUser actor) {
        return queryService.generateSql(ChartQuery.preview(request.spec()),
                new QueryContext(actor.id(), actor.role(), QueryEntry.CHART_PREVIEW));
    }

    /**
     * openapi {@code getChartSql} (PRD US-94): the SQL {@link #getData} would execute now, also for charts of other
     * users who may see them. 404 and 403 not visible come before the grant, spec and dataset-kind checks of
     * {@link QueryService#generateSql}.
     */
    public GeneratedSql getSql(long id, CurrentUser reader) {
        Chart chart = loadVisible(id, reader, QueryEntry.CHART_DATA);
        return queryService.generateSql(ChartQuery.data(chart.spec().value()),
                new QueryContext(reader.id(), reader.role(), QueryEntry.CHART_DATA, id, null));
    }

    // ---- helpers ---------------------------------------------------------------------------------

    /** Only the keys listed for the action in openapi {@code AuditLog.details}; never spec content such as filter values. */
    private void recordAudit(AuditAction action, Chart chart, Map<String, Object> extraDetails) {
        Map<String, Object> details = new HashMap<>(extraDetails);
        details.put("chartType", chart.chartType().name());
        details.put("datasetId", chart.datasetId());
        audit.record(AuditEvent.of(action, AuditTargetType.CHART, chart.id(), chart.name(), details));
    }

    /** Request field names whose stored value changed; empty when the chart was saved as it was. */
    private static List<String> changedFields(Chart before, Chart after) {
        List<String> changed = new ArrayList<>();
        if (!before.name().equals(after.name())) {
            changed.add("name");
        }
        if (!Objects.equals(before.description(), after.description())) {
            changed.add("description");
        }
        if (!before.spec().hasSameContentAs(after.spec())) {
            changed.add("spec");
        }
        return changed;
    }

    private ChartSpecJson normalizedSpecJson(ResolvedSpec resolved) {
        return new ChartSpecJson(json.valueToTree(resolved.spec()));
    }

    private Chart saveRoot(Chart chart) {
        try {
            return repository.save(chart);
        } catch (DataIntegrityViolationException e) {
            if (IntegrityViolations.isForeignKeyViolation(e, OWNER_FOREIGN_KEY)) {
                throw new ApiException(ErrorCode.UNAUTHENTICATED, null, null, Map.of(), e);
            }
            if (IntegrityViolations.isForeignKeyViolation(e, DATASET_FOREIGN_KEY)) {
                throw new ApiException(ErrorCode.CHART_SPEC_INVALID, "引用的数据集不存在",
                        new SpecError("datasetId", ChartSpecErrorReason.DATASET_NOT_FOUND), Map.of(), e);
            }
            throw e;
        }
    }

    private void replaceFieldUsage(long chartId, Collection<Long> fieldIds) {
        try {
            fieldUsageWriter.replace(chartId, fieldIds);
        } catch (DataIntegrityViolationException e) {
            if (IntegrityViolations.isForeignKeyViolation(e, FIELD_USAGE_FOREIGN_KEY)) {
                throw new ApiException(ErrorCode.CHART_SPEC_INVALID, "引用的字段不存在",
                        new SpecError("", ChartSpecErrorReason.FIELD_NOT_FOUND), Map.of(), e);
            }
            throw e;
        }
    }

    /**
     * For every endpoint of a saved chart, before the owner, grant and version checks (架构 §2.18.1).
     *
     * @param entry what the chart is loaded for, {@code null} when that is no query; for the log
     * @throws ApiException 404, or 403 {@code RESOURCE_NOT_VISIBLE} without anything about the chart
     */
    private Chart loadVisible(long id, CurrentUser user, QueryEntry entry) {
        Chart chart = repository.findById(id).orElseThrow(ChartService::notFound);
        boolean onList = chart.visibility() == ResourceVisibility.SPECIFIC_USERS
                && queries.isOnVisibilityList(id, user.id());
        if (!ChartAccess.canSee(user, chart.visibility(), chart.ownerId(), onList)) {
            // Who: the userId of the MDC. No names.
            log.info("resource.visibility_denied resourceType=CHART resourceId={} entry={}", id,
                    entry == null ? "-" : entry);
            throw new ApiException(ErrorCode.RESOURCE_NOT_VISIBLE, NOT_VISIBLE_MESSAGE);
        }
        return chart;
    }

    /**
     * openapi {@code VisibleUserCount}: how many users are on the list is only for whoever may change it, and only
     * while the list counts.
     */
    private boolean seesUserCount(OwnedResource chart, ResourceVisibility visibility, CurrentUser reader) {
        return visibility == ResourceVisibility.SPECIFIC_USERS && ownership.canModify(chart, reader);
    }

    private ChartResponse response(Chart chart, CurrentUser reader) {
        String datasetName = datasets.findNames(List.of(chart.datasetId())).get(chart.datasetId());
        String ownerName = users.findDisplayNames(List.of(chart.ownerId())).get(chart.ownerId());
        Integer userCount = seesUserCount(chart, chart.visibility(), reader)
                ? queries.countVisibleUsers(List.of(chart.id())).get(chart.id()) : null;
        return ChartResponse.from(chart, datasetName, ownerName, userCount);
    }

    private Instant now() {
        // timestamptz keeps microseconds; truncating here makes the response equal to what a later read returns.
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, null, new NotFoundDetails(NotFoundDetails.ResourceType.CHART));
    }
}
