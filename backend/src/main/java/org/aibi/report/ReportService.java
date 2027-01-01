package org.aibi.report;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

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
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.OwnershipGuard;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.dataset.api.DatasetDirectory;
import org.aibi.export.DownloadName;
import org.aibi.query.QueryService;
import org.aibi.query.request.FieldValuesQuery;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.result.FieldValues;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.formula.FormulaChecks.CheckedFormula;
import org.aibi.report.render.ReportRenderer;
import org.aibi.report.render.ReportResult;
import org.aibi.report.render.ReportSql;
import org.aibi.report.template.Parents;
import org.aibi.report.template.ReportInvalidDetails;
import org.aibi.report.template.ReportInvalidReason;
import org.aibi.report.template.ReportProblem;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.SentPositions;
import org.aibi.report.template.TemplateNormalizer;
import org.aibi.report.template.TemplateParser;
import org.aibi.report.template.TemplateUsage;
import org.aibi.report.template.TemplateValidator;
import org.aibi.user.api.UserDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reports: list, detail, template, create, update, delete (PRD US-96, US-97, 架构 §2.15). Roles are enforced on the
 * controller. For one report the checks here are, in this order: it exists (404), {@link ReportAccess} (403
 * {@code RESOURCE_NOT_VISIBLE}), the owner (403), the grants for its datasets (403), its version (409), the template.
 *
 * <p>Who may see a report besides the two shortcuts here: {@link ReportVisibilityService}.
 *
 * <p>A template is checked outside the transaction that saves it; that one writes {@code report} first, then the
 * derived tables and the audit row (数据模型 §1.1, 架构 §2.13.2).
 */
@Service
public class ReportService {

    private static final Logger log = LoggerFactory.getLogger(ReportService.class);

    private static final String OWNER_FOREIGN_KEY = "fk_report_owner_id";
    private static final String DATASET_FOREIGN_KEY = "fk_report_dataset_dataset_id";
    private static final String FIELD_FOREIGN_KEY = "fk_report_field_usage_field";
    private static final String MASKED_INVALID_MESSAGE = "报表需要所有者处理";
    private static final String MASKED_TOO_LARGE_MESSAGE = "数据太多，请缩小参数范围";

    private final ReportRepository repository;
    private final ReportQueries queries;
    private final ReportUsageWriter usageWriter;
    private final DatasetDirectory datasets;
    private final DatasetLookup datasetLookup;
    private final UserDirectory users;
    private final OwnershipGuard ownership;
    private final TransactionTemplate transactions;
    private final TransactionTemplate readOnlySnapshots;
    private final Clock clock;
    private final JsonMapper json;
    private final AuditRecorder audit;
    private final ReportRenderer renderer;
    private final QueryService queryService;

    ReportService(ReportRepository repository, ReportQueries queries, ReportUsageWriter usageWriter,
            DatasetDirectory datasets, DatasetLookup datasetLookup, UserDirectory users, OwnershipGuard ownership,
            TransactionTemplate transactions, Clock clock, JsonMapper json, AuditRecorder audit,
            ReportRenderer renderer, QueryService queryService) {
        this.repository = repository;
        this.queries = queries;
        this.usageWriter = usageWriter;
        this.datasets = datasets;
        this.datasetLookup = datasetLookup;
        this.users = users;
        this.ownership = ownership;
        this.transactions = transactions;
        this.readOnlySnapshots = readOnlyRepeatableRead(transactions);
        this.clock = clock;
        this.json = json;
        this.audit = audit;
        this.renderer = renderer;
        this.queryService = queryService;
    }

    private static TransactionTemplate readOnlyRepeatableRead(TransactionTemplate transactions) {
        TransactionTemplate snapshot = new TransactionTemplate(
                Objects.requireNonNull(transactions.getTransactionManager(), "transactionManager"));
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return snapshot;
    }

    /** openapi {@code listReports}: {@code total} counts only what the reader may see, like the rows. */
    @Transactional(readOnly = true)
    public PageResult<ReportResponse.Summary> list(PageQuery query, CurrentUser reader) {
        return list(query, null, reader);
    }

    /**
     * openapi {@code listReports} with optional ADMIN-only {@code datasourceId} filter (CR-008 §7.2): matches reports
     * referencing any dataset on that datasource via {@code report_dataset} (both source datasets and parameter
     * {@code optionSource} datasets), including unpublished reports. A missing datasource yields an empty page.
     */
    @Transactional(readOnly = true)
    public PageResult<ReportResponse.Summary> list(PageQuery query, Long datasourceId, CurrentUser reader) {
        Set<Long> onDatasource = datasourceId == null ? null : datasets.findIdsByDatasource(datasourceId);
        PageResult<ReportQueries.SummaryRow> page = queries.list(query, onDatasource, reader);
        Map<Long, String> owners = users.findDisplayNames(
                page.items().stream().map(ReportQueries.SummaryRow::ownerId).distinct().toList());
        Map<Long, Integer> userCounts = queries.countVisibleUsers(page.items().stream()
                .filter(row -> ReportAccess.seesUserCount(reader, row.visibility(), row.ownerId()))
                .map(ReportQueries.SummaryRow::id).toList());
        return page.map(row -> ReportResponse.Summary.from(row, owners.get(row.ownerId()), userCounts.get(row.id())));
    }

    /**
     * openapi {@code getReport}: needs no grant, an owner without one can still find what to delete. In one snapshot:
     * the list belongs to the report returned.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ReportResponse get(long id, CurrentUser reader) {
        Report report = load(id);
        requireVisible(report, onList(report, reader), reader, null);
        return response(report, reader);
    }

    /**
     * openapi {@code getReportTemplate}: as stored, also when it is not valid any more. In one snapshot: the datasets
     * checked and the list are those of the template returned.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ReportResponse.TemplateDetail getTemplate(long id, CurrentUser reader) {
        Report report = load(id);
        requireVisible(report, onList(report, reader), reader, null);
        ownership.requireCanModify(report, reader);
        requireUsable(reader, queries.findDatasetIds(id));
        return ReportResponse.TemplateDetail.from(report);
    }

    /** openapi {@code createReport}: always unpublished. */
    public ReportResponse create(ReportRequests.Create request, CurrentUser actor) {
        ReportTemplate template = checked(request.template(), actor, true).template();
        Report toSave = Report.create(request.name().strip(), request.description(), template.templateVersion(),
                templateJson(template), actor.id(), now());
        return transactions.execute(status -> {
            Report saved = saveRoot(toSave);
            replaceUsage(saved.id(), template);
            recordAudit(AuditAction.REPORT_CREATED, saved, TemplateUsage.datasetIds(template), null);
            log.info("report created id={} datasetIds={} cells={}", saved.id(), TemplateUsage.datasetIds(template),
                    saved.template().cellCount());
            return response(saved, actor);
        });
    }

    /**
     * openapi {@code updateReport}. Both the datasets of the stored template and those of the new one need a grant, also
     * when only the name changes. A publish or another save in between changes the version, so saving fails with 409.
     */
    public ReportResponse update(long id, ReportRequests.Update request, CurrentUser actor) {
        StoredReport snapshot = loadSnapshot(id, actor);
        Report current = snapshot.report();
        requireVisible(current, snapshot.onList(), actor, null);
        ownership.requireCanModify(current, actor);
        requireUsable(actor, snapshot.datasetIds());
        OptimisticLocks.requireVersion(request.version(), current.version());
        ReportTemplate template = checked(request.template(), actor, true).template();
        Report changed = current.withChanges(request.name().strip(), request.description(),
                template.templateVersion(), templateJson(template), request.version(), now());
        return transactions.execute(status -> {
            Report saved = OptimisticLocks.save(() -> saveRoot(changed), () -> queries.findVersion(id),
                    NotFoundDetails.ResourceType.REPORT);
            replaceUsage(id, template);
            recordAudit(AuditAction.REPORT_UPDATED, saved, TemplateUsage.datasetIds(template),
                    changedFields(current, saved));
            log.info("report updated id={} datasetIds={} cells={}", id, TemplateUsage.datasetIds(template),
                    saved.template().cellCount());
            return response(saved, actor);
        });
    }

    /** openapi {@code deleteReport}: needs no grant. Nothing refers to a report; the derived rows go with it. */
    @Transactional
    public void delete(long id, CurrentUser actor) {
        // Lock before reading: delete has no version. Two concurrent deletes would both succeed and leave two audit rows.
        queries.lock(id);
        Report report = load(id);
        requireVisible(report, onList(report, actor), actor, null);
        ownership.requireCanModify(report, actor);
        List<Long> datasetIds = queries.findDatasetIds(id);
        repository.deleteById(id);
        recordAudit(AuditAction.REPORT_DELETED, report, datasetIds, null);
        log.info("report deleted id={}", id);
    }

    /**
     * openapi {@code publishReport}: sets visibility to {@code ALL_USERS} (PRD US-96, US-97, CR-008 §7.2). Requires
     * grants for every dataset in {@code report_dataset} (ascending), checks {@code version}, increments it and records
     * {@code REPORT_PUBLISHED} even when the report is already {@code ALL_USERS}.
     */
    public ReportResponse publish(long id, ReportRequests.VisibilityAction request, CurrentUser actor) {
        StoredReport snapshot = loadSnapshot(id, actor);
        Report current = snapshot.report();
        requireVisible(current, snapshot.onList(), actor, null);
        ownership.requireCanModify(current, actor);
        requireUsable(actor, snapshot.datasetIds());
        OptimisticLocks.requireVersion(request.version(), current.version());
        Report changed = current.withVisibility(ReportVisibility.ALL_USERS, request.version(), now());
        return transactions.execute(status -> {
            Report saved = OptimisticLocks.save(() -> saveRoot(changed), () -> queries.findVersion(id),
                    NotFoundDetails.ResourceType.REPORT);
            recordVisibilityAudit(AuditAction.REPORT_PUBLISHED, saved, current.visibility(), snapshot.datasetIds());
            log.info("report published id={} visibilityFrom={} visibilityTo={} datasetIds={}", id,
                    current.visibility(), saved.visibility(), snapshot.datasetIds());
            return response(saved, actor);
        });
    }

    /**
     * openapi {@code unpublishReport}: sets visibility to {@code UNPUBLISHED} (PRD US-96, US-97, CR-008 §7.2). Only
     * narrows visibility, so no datasource grant is required; checks {@code version}, increments it and records
     * {@code REPORT_UNPUBLISHED} even when the report is already {@code UNPUBLISHED}.
     */
    public ReportResponse unpublish(long id, ReportRequests.VisibilityAction request, CurrentUser actor) {
        StoredReport snapshot = loadSnapshot(id, actor);
        Report current = snapshot.report();
        requireVisible(current, snapshot.onList(), actor, null);
        ownership.requireCanModify(current, actor);
        OptimisticLocks.requireVersion(request.version(), current.version());
        Report changed = current.withVisibility(ReportVisibility.UNPUBLISHED, request.version(), now());
        return transactions.execute(status -> {
            Report saved = OptimisticLocks.save(() -> saveRoot(changed), () -> queries.findVersion(id),
                    NotFoundDetails.ResourceType.REPORT);
            recordVisibilityAudit(AuditAction.REPORT_UNPUBLISHED, saved, current.visibility(), null);
            log.info("report unpublished id={} visibilityFrom={} visibilityTo={}", id, current.visibility(),
                    saved.visibility());
            return response(saved, actor);
        });
    }

    /**
     * openapi {@code previewReport}: validates, queries and renders an unsaved template. The caller is the designer, so
     * full template/data/limit details are returned; database errors follow {@code QueryFailedDetails} by role and source.
     */
    public ReportResult preview(ReportRequests.Preview request, CurrentUser actor) {
        ValidatedTemplate validated = checked(request.template(), actor, true);
        return renderer.render(validated.template(), validated.parents(), validated.formulas(), validated.datasets(),
                request.parameters(), QueryContext.ofReport(actor.id(), actor.role(), QueryEntry.REPORT_PREVIEW, null),
                false);
    }

    /**
     * openapi {@code renderReport}: queries and renders a saved report without holding a metadb transaction during
     * validation or external queries. The report, its {@code report_dataset} rows and whether the reader is on its
     * visibility list are read together in one short read-only {@code REPEATABLE READ} snapshot ({@link #loadSnapshot}),
     * so concurrent edits, deletes or changes of the visibility cannot mismatch them.
     *
     * <p>Unpublished reports require grants for every involved dataset (including unused sources and parameter
     * {@code optionSource} datasets) and run under {@link QueryEntry#REPORT_PREVIEW}; published reports need no grant
     * and run under {@link QueryEntry#REPORT_DATA}. When {@link ReportAccess#seesDetails} is {@code false}, report
     * errors are masked in one place ({@link #maskIfHidden}) and {@code genericErrors = true} is passed to
     * {@code QueryService}.
     */
    public ReportResult render(long id, Map<String, JsonNode> parameters, CurrentUser reader) {
        return runStored(loadSnapshot(id, reader), reader, QueryEntry.REPORT_DATA, (validated, ctx, genericErrors) ->
                renderer.render(validated.template(), validated.parents(), validated.formulas(), validated.datasets(),
                        parameters, ctx, genericErrors));
    }

    /**
     * openapi {@code exportReport}: the same access, checks, limits and masked errors as {@link #render}, with fresh
     * data; a published report runs under {@link QueryEntry#REPORT_EXPORT}. The file is handed out only once
     * {@code REPORT_EXPORTED} is committed (CR-008 §6.3).
     */
    public ReportFile export(long id, Map<String, JsonNode> parameters, CurrentUser reader) {
        StoredReport snapshot = loadSnapshot(id, reader);
        Report report = snapshot.report();
        ReportRenderer.Export export = runStored(snapshot, reader, QueryEntry.REPORT_EXPORT,
                (validated, ctx, genericErrors) -> renderer.export(report.name(), validated.template(),
                        validated.parents(), validated.formulas(), validated.datasets(), parameters, ctx,
                        genericErrors));
        transactions.executeWithoutResult(status -> recordExportAudit(report, export));
        log.info("report exported id={} rows={} columns={} fileBytes={}", id, export.rowCount(),
                export.columnCount(), export.xlsx().length);
        return new ReportFile(DownloadName.contentDisposition(report.name()), export.xlsx());
    }

    /**
     * openapi {@code previewReportSql} (PRD US-94): the SQL {@link #preview} would run now. Neither connects to a
     * datasource nor writes anything.
     */
    public ReportSql previewSql(ReportRequests.Preview request, CurrentUser actor) {
        return generateSql(checked(request.template(), actor, true), request.parameters(), actor, null);
    }

    /**
     * openapi {@code getReportSql} (PRD US-94): the SQL {@link #render} would run now, for whoever may read the template.
     * It names sources, fields and fixed filter values, so unlike the result it is not opened by publishing the report:
     * {@link #runStored} is not for it.
     */
    public ReportSql getSql(long id, Map<String, JsonNode> parameters, CurrentUser reader) {
        StoredReport snapshot = loadSnapshot(id, reader);
        Report report = snapshot.report();
        requireVisible(report, snapshot.onList(), reader, QueryEntry.REPORT_PREVIEW);
        ownership.requireCanModify(report, reader);
        // Deleted since the snapshot, when somebody else has saved the report without it.
        requireUsableOrInvalid(reader, snapshot.datasetIds());
        return generateSql(checked(report.template().value(), reader, true, Set.copyOf(snapshot.datasetIds())),
                parameters, reader, id);
    }

    private ReportSql generateSql(ValidatedTemplate validated, Map<String, JsonNode> parameters, CurrentUser reader,
            Long reportId) {
        try {
            return renderer.generateSql(validated.template(), validated.parents(), validated.datasets(), parameters,
                    QueryContext.ofReport(reader.id(), reader.role(), QueryEntry.REPORT_PREVIEW, reportId));
        } catch (ApiException e) {
            throw e.code() == ErrorCode.NOT_FOUND ? datasetDeleted(e) : e;
        }
    }

    /** An {@code .xlsx} file and the {@code Content-Disposition} that names it. */
    record ReportFile(String contentDisposition, byte[] content) {
    }

    @FunctionalInterface
    private interface StoredRun<T> {
        T run(ValidatedTemplate validated, QueryContext ctx, boolean genericErrors);
    }

    /** What viewing and exporting share, see {@link #render}. */
    private <T> T runStored(StoredReport snapshot, CurrentUser reader, QueryEntry publishedEntry, StoredRun<T> run) {
        Report report = snapshot.report();
        requireVisible(report, snapshot.onList(), reader, publishedEntry);
        List<Long> storedDatasetIds = snapshot.datasetIds();
        boolean unpublished = report.visibility() == ReportVisibility.UNPUBLISHED;
        if (unpublished) {
            requireUsable(reader, storedDatasetIds);
        }
        boolean seesDetails = ReportAccess.seesDetails(reader, report.ownerId(), storedDatasetIds, datasets);
        QueryEntry entry = unpublished ? QueryEntry.REPORT_PREVIEW : publishedEntry;
        Set<Long> alreadyChecked = unpublished ? Set.copyOf(storedDatasetIds) : Set.of();
        return maskIfHidden(seesDetails, () -> run.run(
                checked(report.template().value(), reader, unpublished, alreadyChecked),
                QueryContext.ofReport(reader.id(), reader.role(), entry, report.id()), !seesDetails));
    }

    /**
     * openapi {@code listReportParameterValues} (CR-008 §6.1, §7.2): enumerates distinct non-null option values of a
     * saved report's parameter. Order of checks: 404 ({@code REPORT}) → 403 {@code RESOURCE_NOT_VISIBLE} → 403
     * {@code DATASOURCE_NOT_GRANTED} (only when {@code UNPUBLISHED}) → 422 {@code REPORT_INVALID} (masked per
     * {@link ReportAccess#seesDetails}) → 404 ({@code REPORT_PARAMETER}) → 400 {@code VALIDATION_FAILED} (unsupported
     * type or missing {@code optionSource}) → query.
     */
    public FieldValues listParameterValues(long id, String parameterId, String q, CurrentUser reader) {
        StoredReport snapshot = loadSnapshot(id, reader);
        Report report = snapshot.report();
        requireVisible(report, snapshot.onList(), reader, QueryEntry.REPORT_PARAMETER_VALUES);
        List<Long> storedDatasetIds = snapshot.datasetIds();
        boolean unpublished = report.visibility() == ReportVisibility.UNPUBLISHED;
        if (unpublished) {
            requireUsable(reader, storedDatasetIds);
        }
        boolean seesDetails = ReportAccess.seesDetails(reader, report.ownerId(), storedDatasetIds, datasets);
        QueryEntry entry = unpublished ? QueryEntry.REPORT_PREVIEW : QueryEntry.REPORT_PARAMETER_VALUES;
        Set<Long> alreadyChecked = unpublished ? Set.copyOf(storedDatasetIds) : Set.of();
        ValidatedTemplate validated = maskIfHidden(seesDetails,
                () -> checked(report.template().value(), reader, unpublished, alreadyChecked));
        ReportTemplate.Parameter param = validated.template().parameters().stream()
                .filter(p -> p.id().equals(parameterId))
                .findFirst()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, null,
                        new NotFoundDetails(NotFoundDetails.ResourceType.REPORT_PARAMETER)));
        if ((param.type() != ReportTemplate.ParameterType.SINGLE_SELECT
                && param.type() != ReportTemplate.ParameterType.MULTI_SELECT)
                || param.optionSource() == null) {
            throw new ValidationFailedException(List.of(new FieldErrorItem("parameterId", FieldErrorItem.TYPE_MISMATCH,
                    "只有配置了候选值来源的单选或多选参数支持查询候选值")));
        }
        return queryService.listFieldValues(
                FieldValuesQuery.reportParameter(entry, param.optionSource().datasetId(),
                        param.optionSource().fieldId(), q, !seesDetails),
                QueryContext.ofReport(reader.id(), reader.role(), entry, id));
    }

    // ---- the template ------------------------------------------------------------------------------

    private record ValidatedTemplate(ReportTemplate template, Parents parents, List<CheckedFormula> formulas,
            Map<Long, DatasetLookup.Dataset> datasets) {
    }

    private ValidatedTemplate checked(JsonNode sent, CurrentUser actor, boolean requireGrants) {
        return checked(sent, actor, requireGrants, Set.of());
    }

    /**
     * All checks of a template (openapi {@code ReportTemplate}), in its normal form. When {@code requireGrants} is
     * {@code true}, grants are checked between step 3 and step 4 (skipping any IDs already verified on this request) so
     * nobody learns dataset fields from errors.
     */
    private ValidatedTemplate checked(JsonNode sent, CurrentUser actor, boolean requireGrants, Set<Long> alreadyChecked) {
        ReportTemplate parsed = TemplateParser.parse(sent);
        ReportTemplate template = TemplateNormalizer.normalize(parsed);
        Collection<Long> datasetIds = TemplateUsage.datasetIds(template);
        requireExisting(template, datasets.findNames(datasetIds).keySet());
        if (requireGrants) {
            List<Long> toCheck = datasetIds.stream().filter(id -> !alreadyChecked.contains(id)).toList();
            // Deleted since step 3. Of the new template only: a 404 of this request means the report itself.
            requireUsableOrInvalid(actor, toCheck);
        }
        Map<Long, DatasetLookup.Dataset> resolvedDatasets = new HashMap<>(datasetIds.size() * 2);
        for (long datasetId : datasetIds) {
            DatasetLookup.Dataset dataset = datasetLookup.find(datasetId)
                    .orElseThrow(() -> datasetDeleted(null));
            resolvedDatasets.put(datasetId, dataset);
        }
        TemplateValidator.Checked checked = TemplateValidator.validate(template, resolvedDatasets, SentPositions.of(parsed));
        ReportTemplate resolvedTemplate = TemplateValidator.resolveParameterValueTypes(template, resolvedDatasets);
        return new ValidatedTemplate(resolvedTemplate, checked.parents(), checked.formulas(), resolvedDatasets);
    }

    /**
     * Single place that masks {@code REPORT_INVALID}, {@code REPORT_DATA_INVALID} and {@code REPORT_TOO_LARGE} when the
     * caller may not see error details (CR-008 §7.2, 架构 §2.15.6): fixed message, no {@code details}, no {@code cause}.
     */
    private static <T> T maskIfHidden(boolean seesDetails, Supplier<T> action) {
        try {
            return action.get();
        } catch (ApiException e) {
            if (!seesDetails && isMaskableReportError(e.code())) {
                String message = e.code() == ErrorCode.REPORT_TOO_LARGE
                        ? MASKED_TOO_LARGE_MESSAGE
                        : MASKED_INVALID_MESSAGE;
                throw new ApiException(e.code(), message);
            }
            throw e;
        }
    }

    private static boolean isMaskableReportError(ErrorCode code) {
        return code == ErrorCode.REPORT_INVALID
                || code == ErrorCode.REPORT_DATA_INVALID
                || code == ErrorCode.REPORT_TOO_LARGE;
    }

    /** Step 3: checks existence of both parameter {@code optionSource} datasets and source datasets. */
    private static void requireExisting(ReportTemplate template, Set<Long> existing) {
        List<ReportProblem> problems = new ArrayList<>();
        for (int i = 0; i < template.parameters().size(); i++) {
            ReportTemplate.Parameter param = template.parameters().get(i);
            if (param.optionSource() != null && !existing.contains(param.optionSource().datasetId())) {
                problems.add(ReportProblem.ofTemplate("parameters[" + i + "].optionSource.datasetId",
                        ReportInvalidReason.DATASET_NOT_FOUND,
                        "参数“" + param.name() + "”的候选值数据集不存在，请重新选择"));
            }
        }
        for (int i = 0; i < template.sources().size(); i++) {
            ReportTemplate.Source source = template.sources().get(i);
            if (!existing.contains(source.datasetId())) {
                problems.add(ReportProblem.ofSource("sources[" + i + "].datasetId", source.id(),
                        ReportInvalidReason.DATASET_NOT_FOUND, "来源“" + source.name() + "”的数据集不存在，请重新选择"));
            }
        }
        if (!problems.isEmpty()) {
            throw ReportInvalidDetails.exception(problems);
        }
    }

    /** @param datasetIds ascending: the first one without a grant is refused */
    private void requireUsable(CurrentUser user, Collection<Long> datasetIds) {
        datasetIds.forEach(datasetId -> datasets.requireUsable(user, datasetId));
    }

    /** {@link #requireUsable} where a 404 must only be about the report: a dataset that is gone is a problem of the template. */
    private void requireUsableOrInvalid(CurrentUser user, Collection<Long> datasetIds) {
        try {
            requireUsable(user, datasetIds);
        } catch (ApiException e) {
            throw e.code() == ErrorCode.NOT_FOUND ? datasetDeleted(e) : e;
        }
    }

    private ReportTemplateJson templateJson(ReportTemplate template) {
        return new ReportTemplateJson(json.valueToTree(template));
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private Report saveRoot(Report report) {
        try {
            return repository.save(report);
        } catch (DataIntegrityViolationException e) {
            if (IntegrityViolations.isForeignKeyViolation(e, OWNER_FOREIGN_KEY)) {
                throw new ApiException(ErrorCode.UNAUTHENTICATED, null, null, Map.of(), e);
            }
            throw e;
        }
    }

    /** A dataset or field deleted since the checks ends as the 422 the checks would have given (架构 §2.5.4). */
    private void replaceUsage(long reportId, ReportTemplate template) {
        try {
            usageWriter.replace(reportId, template);
        } catch (DataIntegrityViolationException e) {
            if (IntegrityViolations.isForeignKeyViolation(e, DATASET_FOREIGN_KEY)) {
                throw datasetDeleted(e);
            }
            if (IntegrityViolations.isForeignKeyViolation(e, FIELD_FOREIGN_KEY)) {
                throw ReportInvalidDetails.exception(ReportProblem.ofTemplate("",
                        ReportInvalidReason.FIELD_NOT_FOUND, "引用的字段不存在"), e);
            }
            throw e;
        }
    }

    /** The dataset existed in step 3; the answer is the same whenever it was deleted after that. */
    private static ApiException datasetDeleted(RuntimeException cause) {
        return ReportInvalidDetails.exception(ReportProblem.ofTemplate("", ReportInvalidReason.DATASET_NOT_FOUND,
                "引用的数据集不存在"), cause);
    }

    /** Only the keys listed for the action in openapi {@code AuditLog.details}, nothing else of the template. */
    private void recordAudit(AuditAction action, Report report, Collection<Long> datasetIds,
            List<String> changedFields) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("datasetIds", List.copyOf(datasetIds));
        details.put("cellCount", report.template().cellCount());
        if (changedFields != null) {
            details.put("changedFields", changedFields);
        }
        audit.record(AuditEvent.of(action, AuditTargetType.REPORT, report.id(), report.name(), details));
    }

    /** Audit details for {@code REPORT_PUBLISHED} and {@code REPORT_UNPUBLISHED} (openapi {@code AuditLog.details}). */
    private void recordVisibilityAudit(AuditAction action, Report report, ReportVisibility visibilityFrom,
            Collection<Long> datasetIds) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("visibilityFrom", visibilityFrom.name());
        details.put("visibilityTo", report.visibility().name());
        if (datasetIds != null) {
            details.put("datasetIds", List.copyOf(datasetIds));
        }
        audit.record(AuditEvent.of(action, AuditTargetType.REPORT, report.id(), report.name(), details));
    }

    /** Names of parameters, not their values, and nothing of the data (openapi {@code AuditLog.details}). */
    private void recordExportAudit(Report report, ReportRenderer.Export export) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("rowCount", export.rowCount());
        details.put("columnCount", export.columnCount());
        details.put("cellCount", export.rowCount() * export.columnCount());
        details.put("parameterNames", export.parameterNames());
        details.put("fileBytes", export.xlsx().length);
        audit.record(AuditEvent.of(AuditAction.REPORT_EXPORTED, AuditTargetType.REPORT, report.id(), report.name(),
                details));
    }

    /** Request field names whose stored value changed; empty when the report was saved as it was. */
    private static List<String> changedFields(Report before, Report after) {
        List<String> changed = new ArrayList<>();
        if (!before.name().equals(after.name())) {
            changed.add("name");
        }
        if (!Objects.equals(before.description(), after.description())) {
            changed.add("description");
        }
        if (!before.template().hasSameContentAs(after.template())) {
            changed.add("template");
        }
        return changed;
    }

    /** @param onList of the user it was read for, see {@link #onList} */
    private record StoredReport(Report report, List<Long> datasetIds, boolean onList) {
    }

    /**
     * Reads {@code report}, its {@code report_dataset} rows and whether {@code user} is on its visibility list in one
     * short read-only {@code REPEATABLE READ} transaction (按人可见范围设计 §3.3), releasing the metadb connection
     * immediately before any grant check, template check, query or write.
     */
    private StoredReport loadSnapshot(long id, CurrentUser user) {
        return readOnlySnapshots.execute(status -> {
            Report report = load(id);
            return new StoredReport(report, queries.findDatasetIds(id), onList(report, user));
        });
    }

    /** Only asked for {@code SPECIFIC_USERS}, the list does not count otherwise. In the transaction of the report. */
    private boolean onList(Report report, CurrentUser user) {
        return report.visibility() == ReportVisibility.SPECIFIC_USERS
                && queries.isOnVisibilityList(report.id(), user.id());
    }

    private static void requireVisible(Report report, boolean onList, CurrentUser user, QueryEntry entry) {
        ReportAccess.requireVisible(user, report.id(), report.visibility(), report.ownerId(), onList, entry);
    }

    private Report load(long id) {
        return repository.findById(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, null,
                new NotFoundDetails(NotFoundDetails.ResourceType.REPORT)));
    }

    private ReportResponse response(Report report, CurrentUser reader) {
        Integer userCount = ReportAccess.seesUserCount(reader, report.visibility(), report.ownerId())
                ? queries.countVisibleUsers(List.of(report.id())).get(report.id()) : null;
        return ReportResponse.from(report, users.findDisplayNames(List.of(report.ownerId())).get(report.ownerId()),
                userCount);
    }

    private Instant now() {
        // timestamptz keeps microseconds; truncating here makes the response equal to what a later read returns.
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
