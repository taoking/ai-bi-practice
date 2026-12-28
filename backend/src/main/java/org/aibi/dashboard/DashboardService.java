package org.aibi.dashboard;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

import org.aibi.chart.api.ChartDirectory;
import org.aibi.chart.api.ChartFile;
import org.aibi.chart.api.ChartFiles;
import org.aibi.chart.api.ChartSnapshot;
import org.aibi.chart.api.ChartSummary;
import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.audit.AuditTargetType;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.persistence.IntegrityViolations;
import org.aibi.common.persistence.OptimisticLocks;
import org.aibi.common.reference.ResourceType;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.OwnedResource;
import org.aibi.common.security.OwnershipGuard;
import org.aibi.common.security.ResourceVisibility;
import org.aibi.common.security.Role;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.dataset.api.DatasetDirectory;
import org.aibi.query.QueryService;
import org.aibi.query.request.ChartQuery;
import org.aibi.query.request.ExtraFilter;
import org.aibi.query.request.ExtraFilterException;
import org.aibi.query.request.FieldValuesQuery;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.result.FieldValues;
import org.aibi.query.result.GeneratedSql;
import org.aibi.query.result.QueryResult;
import org.aibi.user.api.UserDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Dashboard CRUD, chart data execution with global and cross filters, its SQL, and filter candidate value enumeration
 * (PRD US-60～US-64, US-35, US-70, US-72, US-73, US-94; openapi tag {@code dashboards}).
 *
 * <p>Every endpoint of a saved dashboard first checks that the user may see it, and the list has only such dashboards
 * (US-98, 架构 §2.18.1, {@link DashboardAccess}). What comes from one of its charts also needs the right to see that
 * chart (架构 §2.18.3).
 *
 * <p>Writes follow 数据模型 §1.1: validate layout and filters after role / 404 / ownership / version checks, write the
 * {@code dashboard} aggregate root first, then rewrite {@code dashboard_chart} and {@code dashboard_filter_usage} in
 * the same transaction. Data endpoints ({@link #getChartData}, {@link #listFilterValues}) and {@link #getChartSql}
 * intentionally run without an outer metadata transaction so slow user queries never hold a metadata DB connection
 * (架构 §2.6.1, §2.6.4).
 *
 * <p>Every write also records its audit row in that transaction, so neither exists without the other (架构 §2.13.2).
 * The calls stay outside the {@code try} blocks that translate violations of the dashboard's own constraints.
 */
@Service
public class DashboardService {

    private static final Logger log = LoggerFactory.getLogger(DashboardService.class);

    static final String DATE_RANGE_VALUES_UNSUPPORTED_MESSAGE = "日期范围筛选器不支持查询候选值";
    private static final String OWNER_FOREIGN_KEY = "fk_dashboard_owner_id";
    private static final String CHART_FOREIGN_KEY = "fk_dashboard_chart_chart_id";
    private static final Set<String> FILTER_USAGE_FOREIGN_KEYS = Set.of(
            "fk_dashboard_filter_usage_dataset_id", "fk_dashboard_filter_usage_field");

    private final DashboardRepository repository;
    private final DashboardQueries queries;
    private final DashboardUsageWriter usageWriter;
    private final DashboardValidator validator;
    private final FilterValueResolver filterValueResolver;
    private final CrossFilterResolver crossFilterResolver;
    private final CrossFilterFields crossFilterFields;
    private final ChartDirectory charts;
    private final DatasetDirectory datasets;
    private final UserDirectory users;
    private final QueryService queryService;
    private final OwnershipGuard ownership;
    private final Clock clock;
    private final AuditRecorder audit;
    private final ChartFiles files;
    private final TransactionTemplate transactions;

    DashboardService(DashboardRepository repository, DashboardQueries queries, DashboardUsageWriter usageWriter,
            DashboardValidator validator, FilterValueResolver filterValueResolver,
            CrossFilterResolver crossFilterResolver, CrossFilterFields crossFilterFields, ChartDirectory charts,
            DatasetDirectory datasets, UserDirectory users, QueryService queryService, OwnershipGuard ownership, Clock clock,
            AuditRecorder audit, ChartFiles files, TransactionTemplate transactions) {
        this.repository = repository;
        this.queries = queries;
        this.usageWriter = usageWriter;
        this.validator = validator;
        this.filterValueResolver = filterValueResolver;
        this.crossFilterResolver = crossFilterResolver;
        this.crossFilterFields = crossFilterFields;
        this.charts = charts;
        this.datasets = datasets;
        this.users = users;
        this.queryService = queryService;
        this.ownership = ownership;
        this.clock = clock;
        this.audit = audit;
        this.files = files;
        this.transactions = transactions;
    }

    /**
     * PRD §2.6, US-60, US-70: only the dashboards {@code reader} may see (US-98); {@code ownerName} and
     * {@code visibleUserCount} cost one extra query each per page (ADR-005 rule 10).
     *
     * @param datasourceId only dashboards with a filter or cross filter on this datasource, each with what it has of
     *                     them (US-95, 架构 §2.14.2); {@code null} = all, without that
     */
    @Transactional(readOnly = true)
    public PageResult<DashboardResponse.Summary> list(PageQuery query, Long datasourceId, CurrentUser reader) {
        DashboardQueries.Publishing publishing = datasourceId == null ? null : publishing(datasourceId);
        PageResult<DashboardQueries.SummaryRow> page = queries.list(query, publishing, reader);
        List<DashboardQueries.SummaryRow> rows = page.items();
        Map<Long, String> owners = users.findDisplayNames(
                rows.stream().map(DashboardQueries.SummaryRow::ownerId).distinct().toList());
        Map<Long, DashboardResponse.DatasourceUsage> usages = publishing == null ? Map.of() : usages(rows, publishing);
        Map<Long, Integer> userCounts = queries.countVisibleUsers(rows.stream()
                .filter(row -> seesUserCount(row, row.visibility(), reader)).map(DashboardQueries.SummaryRow::id)
                .toList());
        return page.map(row -> DashboardResponse.Summary.from(row, owners.get(row.ownerId()), usages.get(row.id()),
                userCounts.get(row.id())));
    }

    private DashboardQueries.Publishing publishing(long datasourceId) {
        Set<Long> datasetIds = datasets.findIdsByDatasource(datasourceId);
        return new DashboardQueries.Publishing(datasetIds, charts.findIdsByDatasets(datasetIds));
    }

    /** One for each row, also when the dashboard was deleted after the list was read. */
    private Map<Long, DashboardResponse.DatasourceUsage> usages(List<DashboardQueries.SummaryRow> rows,
            DashboardQueries.Publishing publishing) {
        Map<Long, List<DashboardLayoutItem>> sources = new HashMap<>();
        Map<Long, Integer> filterCounts = new HashMap<>();
        for (Dashboard dashboard : repository.findAllById(rows.stream().map(DashboardQueries.SummaryRow::id).toList())) {
            sources.put(dashboard.id(), dashboard.layout().items().stream()
                    .filter(i -> i.crossFilter() != null && publishing.chartIds().contains(i.chartId())).toList());
            filterCounts.put(dashboard.id(), (int) dashboard.filters().items().stream()
                    .filter(f -> publishing.datasetIds().contains(f.datasetId())).count());
        }
        Map<Long, CrossFilterFields.Source> current = crossFilterFields.load(
                sources.values().stream().flatMap(List::stream).map(DashboardLayoutItem::chartId).distinct().toList());
        Map<Long, DashboardResponse.DatasourceUsage> usages = new HashMap<>();
        for (DashboardQueries.SummaryRow row : rows) {
            List<DashboardLayoutItem> crossFilters = sources.getOrDefault(row.id(), List.of());
            usages.put(row.id(), new DashboardResponse.DatasourceUsage(filterCounts.getOrDefault(row.id(), 0),
                    crossFilters.size(),
                    (int) crossFilters.stream().filter(i -> CrossFilterFields.isStale(i, current)).count()));
        }
        return usages;
    }

    /**
     * openapi {@code createDashboard}: validates layout and filters (400 {@code VALIDATION_FAILED}), inserts
     * {@code dashboard} root, and writes {@code dashboard_chart} and {@code dashboard_filter_usage} in one transaction.
     */
    @Transactional
    public DashboardResponse create(DashboardRequests.Create request, CurrentUser actor) {
        DashboardValidator.Validated validated = validator.validate(request.layout(), request.filters(), List.of(),
                List.of(), actor);
        Instant now = now();
        Dashboard toSave = Dashboard.create(
                request.name().strip(),
                request.description(),
                new DashboardLayoutJson(validated.layout()),
                new DashboardFiltersJson(validated.filters()),
                actor.id(),
                now);
        Dashboard saved = saveRoot(toSave);
        replaceUsages(saved.id(), validated.layout(), validated.filters());
        recordAudit(AuditAction.DASHBOARD_CREATED, saved, Map.of());
        log.info("dashboard created id={} charts={} filters={}", saved.id(), validated.layout().size(),
                validated.filters().size());
        return response(saved, validated.chartSummaries(), validated.visibleChartIds(),
                validated.crossFilterSources(), actor);
    }

    /**
     * openapi {@code getDashboard}: 404 → 403 not visible; all roles, includes layout, filters and ordered chart
     * summaries as far as the reader may see them.
     */
    @Transactional(readOnly = true)
    public DashboardResponse get(long id, CurrentUser reader) {
        Dashboard dashboard = loadVisible(id, reader, null);
        List<Long> chartIds = dashboard.layout().items().stream().map(DashboardLayoutItem::chartId).toList();
        Map<Long, ChartSummary> chartSummaries = chartIds.isEmpty() ? Map.of() : charts.findSummaries(chartIds);
        Set<Long> visibleChartIds = chartIds.isEmpty() ? Set.of() : charts.findVisibleIds(reader, chartIds);
        return response(dashboard, chartSummaries, visibleChartIds,
                crossFilterFields.load(CrossFilterFields.sourceIds(dashboard.layout().items()).stream()
                        .filter(visibleChartIds::contains).toList()), reader);
    }

    /**
     * openapi {@code updateDashboard}: 404 → 403 not visible → 403 not the owner → 409 {@code VERSION_CONFLICT} → 400
     * business validation ({@code DashboardWriteFields}) → versioned root update, then rewrite derived index tables.
     */
    @Transactional
    public DashboardResponse update(long id, DashboardRequests.Update request, CurrentUser actor) {
        Dashboard current = loadVisible(id, actor, null);
        ownership.requireCanModify(current, actor);
        OptimisticLocks.requireVersion(request.version(), current.version());
        DashboardValidator.Validated validated = validator.validate(request.layout(), request.filters(),
                current.layout().items(), current.filters().items(), actor);
        Dashboard changed = current.withChanges(
                request.name().strip(),
                request.description(),
                new DashboardLayoutJson(validated.layout()),
                new DashboardFiltersJson(validated.filters()),
                request.version(),
                now());
        Dashboard saved = OptimisticLocks.save(() -> saveRoot(changed), () -> queries.findVersion(id),
                NotFoundDetails.ResourceType.DASHBOARD);
        replaceUsages(saved.id(), validated.layout(), validated.filters());
        recordAudit(AuditAction.DASHBOARD_UPDATED, saved, Map.of("changedFields", changedFields(current, saved)));
        log.info("dashboard updated id={} charts={} filters={}", id, validated.layout().size(),
                validated.filters().size());
        return response(saved, validated.chartSummaries(), validated.visibleChartIds(),
                validated.crossFilterSources(), actor);
    }

    /**
     * openapi {@code deleteDashboard}: 404 → 403 not visible → 403 not the owner → delete (dashboards have no referrers;
     * {@code dashboard_chart} and {@code dashboard_filter_usage} cascade automatically, charts themselves stay).
     */
    @Transactional
    public void delete(long id, CurrentUser actor) {
        // Lock before reading: delete has no version. Without it, two concurrent deletes would both succeed and leave
        // two audit rows, and the row could hold the name and counts from before a concurrent update.
        queries.lock(id);
        Dashboard dashboard = loadVisible(id, actor, null);
        ownership.requireCanModify(dashboard, actor);
        repository.deleteById(id);
        recordAudit(AuditAction.DASHBOARD_DELETED, dashboard, Map.of());
        log.info("dashboard deleted id={}", id);
    }

    /**
     * openapi {@code getDashboardChartData} (PRD US-60, US-63, US-64): verifies the reader may see the dashboard, the
     * chart belongs to it via {@code dashboard_chart} and the reader may see the chart too, resolves submitted
     * {@code filterValues} via {@link FilterValueResolver}, then {@code crossFilters} via {@link CrossFilterResolver},
     * executes the saved chart spec with {@code ExtraFilter}s through {@link QueryService}, and attaches
     * {@code ignoredFilterIds} and {@code ignoredCrossFilterChartIds}.
     * No outer {@code @Transactional} so external query execution never holds a metadata DB connection.
     */
    public QueryResult getChartData(long dashboardId, long chartId, DashboardRequests.ChartData request,
            CurrentUser reader) {
        return withFilterValues(dashboardId, chartId, request, reader, QueryEntry.DASHBOARD_CHART_DATA,
                (query, ctx, card) -> queryService.run(query, ctx)
                        .withIgnored(card.filters().ignoredFilterIds(), card.cross().ignoredChartIds()));
    }

    /** Only the audit needs a metadata transaction. Its commit must succeed before delivery. */
    public ChartFile exportChart(long dashboardId, long chartId, DashboardRequests.ChartData request,
            CurrentUser reader) {
        Instant fetchedAt = clock.instant();
        return withFilterValues(dashboardId, chartId, request, reader, QueryEntry.DASHBOARD_CHART_EXPORT,
                (query, ctx, card) -> {
                    QueryResult result = queryService.run(query, ctx);
                    int ignored = card.filters().ignoredFilterIds().size() + card.cross().ignoredChartIds().size();
                    List<String> notes = ignored == 0 ? List.of()
                            : List.of("有 " + ignored + " 个筛选或联动条件没有生效，仪表盘的配置可能已变化");
                    ChartFile file = files.write(card.chart(), result, fetchedAt, notes);
                    transactions.executeWithoutResult(status -> recordExport(card, result, file));
                    return file;
                });
    }

    private void recordExport(Card card, QueryResult result, ChartFile file) {
        ChartSnapshot chart = card.chart();
        audit.record(AuditEvent.of(AuditAction.CHART_EXPORTED, AuditTargetType.CHART, chart.id(), chart.name(),
                Map.of("chartType", chart.chartType().name(), "datasetId", chart.datasetId(),
                        "rowCount", file.rowCount(), "columnCount", file.columnCount(),
                        "truncated", result.truncated(), "fileBytes", file.content().length,
                        "dashboardId", card.dashboard().id(), "dashboardName", card.dashboard().name(),
                        "filterIds", card.filters().appliedFilterIds().stream().sorted().toList(),
                        "crossFilterChartIds", card.cross().appliedChartIds().stream().sorted().toList())));
    }

    /**
     * openapi {@code getDashboardChartSql} (PRD US-94): the SQL {@link #getChartData} would execute for the same
     * request, with the same 404, visibility, filter value and cross filter checks. Who may see it is decided in
     * {@link QueryService#generateSql}, which neither connects to the datasource nor writes anything.
     */
    public GeneratedSql getChartSql(long dashboardId, long chartId, DashboardRequests.ChartData request,
            CurrentUser reader) {
        return withFilterValues(dashboardId, chartId, request, reader, QueryEntry.DASHBOARD_CHART_DATA,
                (query, ctx, card) -> queryService.generateSql(query, ctx)
                        .withIgnored(card.filters().ignoredFilterIds(), card.cross().ignoredChartIds()));
    }

    /**
     * openapi {@code listDashboardFilterValues} (PRD US-35, US-63): enumerates distinct non-null values of the field
     * bound to a dashboard's {@code SELECT} filter. {@code DATE_RANGE} filters are rejected with 400
     * {@code VALIDATION_FAILED} ({@code field = filterId}, {@code code = TYPE_MISMATCH}). Everybody but an ADMIN, the
     * owner too, must see a chart the filter applies to (按人可见范围设计 §6.2). No outer
     * {@code @Transactional} so external query execution never holds a metadata DB connection.
     */
    public FieldValues listFilterValues(long dashboardId, String filterId, String q, CurrentUser reader) {
        Dashboard dashboard = loadVisible(dashboardId, reader, QueryEntry.DASHBOARD_FILTER_VALUES);
        DashboardFilter filter = dashboard.filters().items().stream()
                .filter(f -> f.id().equals(filterId))
                .findFirst()
                .orElseThrow(DashboardService::filterNotFound);
        if (filter.type() == DashboardFilterType.DATE_RANGE) {
            throw new ValidationFailedException(List.of(new FieldErrorItem(
                    "filterId", FieldErrorItem.TYPE_MISMATCH, DATE_RANGE_VALUES_UNSUPPORTED_MESSAGE)));
        }
        if (reader.role() != Role.ADMIN && !hasVisibleTarget(dashboard, filter, reader)) {
            throw DashboardAccess.notVisible(ResourceType.DASHBOARD, dashboardId, QueryEntry.DASHBOARD_FILTER_VALUES,
                    DashboardAccess.NO_FILTER_TARGET_MESSAGE);
        }
        return queryService.listFieldValues(
                FieldValuesQuery.dashboardFilter(filter.datasetId(), filter.fieldId(), q),
                new QueryContext(reader.id(), reader.role(), QueryEntry.DASHBOARD_FILTER_VALUES, null, dashboardId));
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private boolean hasVisibleTarget(Dashboard dashboard, DashboardFilter filter, CurrentUser reader) {
        List<Long> chartIds = dashboard.layout().items().stream().map(DashboardLayoutItem::chartId).toList();
        if (chartIds.isEmpty()) {
            return false;
        }
        List<Long> targets = charts.findSummaries(chartIds).values().stream()
                .filter(chart -> filter.appliesTo(chart.id(), chart.datasetId())).map(ChartSummary::id).toList();
        return !targets.isEmpty() && !charts.findVisibleIds(reader, targets).isEmpty();
    }

    private record Card(Dashboard dashboard, ChartSnapshot chart, FilterValueResolver.Resolved filters,
            CrossFilterResolver.Resolved cross) {
    }

    /** What to do with the query of a chart on a dashboard once filter values and cross filters are merged into it. */
    @FunctionalInterface
    private interface FilteredChartCall<T> {

        T apply(ChartQuery query, QueryContext ctx, Card card);
    }

    /**
     * Shared by data, export and "view SQL" to keep the applied conditions identical. Nothing of the request is looked
     * at before the reader is known to see both the dashboard and the chart: which filters are ignored tells the dataset
     * of the chart.
     */
    private <T> T withFilterValues(long dashboardId, long chartId, DashboardRequests.ChartData request,
            CurrentUser reader, QueryEntry entry, FilteredChartCall<T> call) {
        Dashboard dashboard = loadVisible(dashboardId, reader, entry);
        if (!queries.containsChart(dashboardId, chartId)) {
            throw chartNotFound();
        }
        ChartSnapshot chart = charts.find(chartId).orElseThrow(DashboardService::chartNotFound);
        if (!charts.canSee(reader, chartId)) {
            throw DashboardAccess.notVisible(ResourceType.CHART, chartId, entry,
                    DashboardAccess.CHART_NOT_VISIBLE_MESSAGE);
        }
        FilterValueResolver.Resolved resolved = filterValueResolver.resolve(dashboard, chart,
                request == null ? List.of() : request.filterValues());
        CrossFilterResolver.Resolved crossFilters = crossFilterResolver.resolve(dashboard, chart,
                request == null ? List.of() : request.crossFilters(), reader);
        List<ExtraFilter> extraFilters = new ArrayList<>(resolved.extraFilters());
        extraFilters.addAll(crossFilters.extraFilters());
        try {
            ChartQuery query = entry == QueryEntry.DASHBOARD_CHART_EXPORT
                    ? ChartQuery.dashboardExport(chart.spec(), extraFilters)
                    : ChartQuery.dashboardData(chart.spec(), extraFilters);
            return call.apply(query, new QueryContext(reader.id(), reader.role(), query.entry(), chartId, dashboardId),
                    new Card(dashboard, chart, resolved, crossFilters));
        } catch (ExtraFilterException e) {
            throw CrossFilterResolver.isCrossFilter(e)
                    ? crossFilterResolver.translate(e, crossFilters)
                    : filterValueResolver.translate(e, resolved);
        }
    }

    /** Only the keys listed for the action in openapi {@code AuditLog.details}; never filter default values. */
    private void recordAudit(AuditAction action, Dashboard dashboard, Map<String, Object> extraDetails) {
        Map<String, Object> details = new HashMap<>(extraDetails);
        details.put("chartCount", dashboard.layout().items().size());
        details.put("filterCount", dashboard.filters().items().size());
        audit.record(AuditEvent.of(action, AuditTargetType.DASHBOARD, dashboard.id(), dashboard.name(), details));
    }

    /** Request field names whose stored value changed; empty when the dashboard was saved as it was. */
    private static List<String> changedFields(Dashboard before, Dashboard after) {
        List<String> changed = new ArrayList<>();
        if (!before.name().equals(after.name())) {
            changed.add("name");
        }
        if (!Objects.equals(before.description(), after.description())) {
            changed.add("description");
        }
        if (!before.layout().equals(after.layout())) {
            changed.add("layout");
        }
        if (!before.filters().hasSameContentAs(after.filters())) {
            changed.add("filters");
        }
        return changed;
    }

    private Dashboard saveRoot(Dashboard dashboard) {
        try {
            return repository.save(dashboard);
        } catch (DataIntegrityViolationException e) {
            if (IntegrityViolations.isForeignKeyViolation(e, OWNER_FOREIGN_KEY)) {
                throw new ApiException(ErrorCode.UNAUTHENTICATED, null, null, Map.of(), e);
            }
            throw e;
        }
    }

    private void replaceUsages(long dashboardId, List<DashboardLayoutItem> layout, List<DashboardFilter> filters) {
        List<Long> chartIds = layout.stream().map(DashboardLayoutItem::chartId).toList();
        List<DashboardUsageWriter.FilterUsage> filterUsages = filters.stream()
                .map(f -> new DashboardUsageWriter.FilterUsage(f.id(), f.datasetId(), f.fieldId()))
                .toList();
        try {
            usageWriter.replaceCharts(dashboardId, chartIds);
        } catch (DataIntegrityViolationException e) {
            if (IntegrityViolations.isForeignKeyViolation(e, CHART_FOREIGN_KEY)) {
                throw new ValidationFailedException(List.of(
                        new FieldErrorItem("layout", DashboardValidator.NOT_FOUND, "引用的图表不存在")));
            }
            throw e;
        }
        try {
            usageWriter.replaceFilterUsages(dashboardId, filterUsages);
        } catch (DataIntegrityViolationException e) {
            if (IntegrityViolations.isForeignKeyViolation(e, FILTER_USAGE_FOREIGN_KEYS)) {
                throw new ValidationFailedException(List.of(
                        new FieldErrorItem("filters", DashboardValidator.NOT_FOUND, "引用的数据集或字段不存在")));
            }
            throw e;
        }
    }

    /**
     * openapi {@code VisibleUserCount}: how many users are on the list is only for whoever may change it, and only
     * while the list counts.
     */
    private boolean seesUserCount(OwnedResource dashboard, ResourceVisibility visibility, CurrentUser reader) {
        return visibility == ResourceVisibility.SPECIFIC_USERS && ownership.canModify(dashboard, reader);
    }

    /**
     * What {@code reader} is told of the dashboard, the same for reading and saving (架构 §2.18.3): nothing but the
     * position and the owner of charts they may not see, and unless they may change the dashboard, only the filters that
     * apply to a chart they see. Default values of the others are values of a dataset they may know nothing of. Nor are
     * they told that a chart they may not see is excluded: only charts of the same dataset are. Whoever may change the
     * dashboard is, because saving without the exclusion would make the filter reach that chart.
     *
     * @param visibleChartIds    asked for all charts at once
     * @param crossFilterSources only visible charts
     */
    private DashboardResponse response(Dashboard dashboard, Map<Long, ChartSummary> chartSummaries,
            Set<Long> visibleChartIds, Map<Long, CrossFilterFields.Source> crossFilterSources, CurrentUser reader) {
        Set<Long> userIds = new LinkedHashSet<>();
        userIds.add(dashboard.ownerId());
        for (DashboardLayoutItem item : dashboard.layout().items()) {
            ChartSummary summary = chartSummaries.get(item.chartId());
            if (summary != null) {
                userIds.add(summary.ownerId());
            }
        }
        Map<Long, String> displayNames = users.findDisplayNames(userIds);

        boolean managed = ownership.canModify(dashboard, reader);
        List<DashboardResponse.ChartSummaryItem> orderedCharts = new ArrayList<>(dashboard.layout().items().size());
        for (DashboardLayoutItem item : dashboard.layout().items()) {
            ChartSummary summary = chartSummaries.get(item.chartId());
            if (summary != null) {
                orderedCharts.add(DashboardResponse.ChartSummaryItem.from(summary, displayNames.get(summary.ownerId()),
                        visibleChartIds.contains(summary.id()), managed));
            }
        }
        Predicate<Long> toldExclusions = managed ? chartId -> true : visibleChartIds::contains;
        List<DashboardFilter> filters = dashboard.filters().items();
        if (!managed) {
            filters = filters.stream().filter(filter -> chartSummaries.values().stream()
                    .anyMatch(chart -> visibleChartIds.contains(chart.id())
                            && filter.appliesTo(chart.id(), chart.datasetId())))
                    .map(filter -> filter.withExclusions(toldExclusions)).toList();
        }
        Integer userCount = seesUserCount(dashboard, dashboard.visibility(), reader)
                ? queries.countVisibleUsers(List.of(dashboard.id())).get(dashboard.id()) : null;
        return DashboardResponse.from(dashboard, filters, orderedCharts, displayNames.get(dashboard.ownerId()),
                userCount, visibleChartIds, crossFilterSources, toldExclusions);
    }

    /**
     * For every endpoint of a saved dashboard, before anything else is checked (架构 §2.18.1).
     *
     * @param entry what the dashboard is loaded for, {@code null} when that is no query; for the log
     * @throws ApiException 404, or 403 {@code RESOURCE_NOT_VISIBLE} without anything about the dashboard
     */
    private Dashboard loadVisible(long id, CurrentUser user, QueryEntry entry) {
        Dashboard dashboard = repository.findById(id).orElseThrow(DashboardService::notFound);
        boolean onList = dashboard.visibility() == ResourceVisibility.SPECIFIC_USERS
                && queries.isOnVisibilityList(id, user.id());
        DashboardAccess.requireVisible(user, id, dashboard.visibility(), dashboard.ownerId(), onList, entry);
        return dashboard;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, null, new NotFoundDetails(NotFoundDetails.ResourceType.DASHBOARD));
    }

    static ApiException chartNotFound() {
        return new ApiException(ErrorCode.NOT_FOUND, null, new NotFoundDetails(NotFoundDetails.ResourceType.CHART));
    }

    static ApiException filterNotFound() {
        return new ApiException(ErrorCode.NOT_FOUND, null,
                new NotFoundDetails(NotFoundDetails.ResourceType.DASHBOARD_FILTER));
    }
}
