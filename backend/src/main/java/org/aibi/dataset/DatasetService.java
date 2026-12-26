package org.aibi.dataset;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.persistence.IntegrityViolations;
import org.aibi.common.persistence.OptimisticLocks;
import org.aibi.common.reference.ReferenceRegistry;
import org.aibi.common.reference.ReferencedType;
import org.aibi.common.reference.ResourceInUseDetails;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.OwnershipGuard;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.datasource.api.DatasourceAccess;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceSummary;
import org.aibi.datasource.api.SourceMetadata;
import org.aibi.user.api.UserDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Datasets (PRD US-30, US-31; openapi tag {@code datasets}). Roles are checked on the controller (ADMIN, EDITOR);
 * update and delete check the owner here (EDITOR only its own, PRD §1, 架构 §2.5.3).
 *
 * <p>An EDITOR also needs the right to use the datasource (PRD US-95, 架构 §2.14), for its own datasets too. It is
 * checked after existence and after the owner, whose rule it does not replace. A dataset never changes its datasource,
 * so update has only one to check. Preview and field values are checked by the query module.
 *
 * <p>Writes follow 数据模型 §1.1: the root first (a versioned {@code UPDATE} for changes, so a conflict stops there),
 * then the fields by primary key, in one transaction. Integrity violations are translated where they happen, by
 * constraint name (架构 §2.5.4).
 *
 * <p>Every successful write adds exactly one audit row in the same transaction (架构 §2.13.2). It is recorded after the
 * business statements and outside the blocks that translate their constraint violations: a failing audit insert rolls
 * the write back and stays a 500.
 */
@Service
public class DatasetService {

    private static final Logger log = LoggerFactory.getLogger(DatasetService.class);

    static final String TABLE_NOT_SYNCED_MESSAGE = "表不在元数据里，请先同步元数据";
    static final String IN_USE_MESSAGE = "该数据集正在被图表、仪表盘筛选器或报表引用，不能删除";
    private static final String OWNER_FOREIGN_KEY = "fk_dataset_owner_id";
    private static final String DATASOURCE_FOREIGN_KEY = "fk_dataset_datasource_id";
    /**
     * What refuses deleting a dataset (数据模型 §6): charts, dashboard filters and reports on it, and those on
     * its fields, which the fields' {@code ON DELETE CASCADE} would delete.
     */
    static final Set<String> REFERRER_FOREIGN_KEYS = Set.of("fk_chart_dataset_id", "fk_chart_field_usage_field_id",
            "fk_dashboard_filter_usage_dataset_id", "fk_dashboard_filter_usage_field", "fk_report_dataset_dataset_id",
            "fk_report_field_usage_field");

    private final DatasetRepository repository;
    private final DatasetQueries queries;
    private final DatasetFieldWriter fieldWriter;
    private final DatasourceCatalog datasources;
    private final DatasourceAccess access;
    private final SourceMetadata metadata;
    private final UserDirectory users;
    private final OwnershipGuard ownership;
    private final ReferenceRegistry references;
    private final Clock clock;
    private final AuditRecorder audit;

    DatasetService(DatasetRepository repository, DatasetQueries queries, DatasetFieldWriter fieldWriter,
            DatasourceCatalog datasources, DatasourceAccess access, SourceMetadata metadata, UserDirectory users,
            OwnershipGuard ownership, ReferenceRegistry references, Clock clock, AuditRecorder audit) {
        this.repository = repository;
        this.queries = queries;
        this.fieldWriter = fieldWriter;
        this.datasources = datasources;
        this.access = access;
        this.metadata = metadata;
        this.users = users;
        this.ownership = ownership;
        this.references = references;
        this.clock = clock;
        this.audit = audit;
    }

    /**
     * PRD §2.6, US-70; {@code datasourceName} and {@code ownerName} with one extra query each per page (ADR-005 rule
     * 10). Only datasets on datasources the reader may use, also in {@code total} (US-95).
     */
    public PageResult<DatasetResponse.Summary> list(PageQuery query, Long datasourceId, CurrentUser reader) {
        PageResult<DatasetQueries.Row> page = queries.list(query, access.usable(reader), datasourceId);
        List<Dataset> datasets = page.items().stream().map(DatasetQueries.Row::dataset).toList();
        Map<Long, String> owners = users.findDisplayNames(datasets.stream().map(Dataset::ownerId).distinct().toList());
        Map<Long, DatasourceSummary> sources = datasources.findSummaries(
                datasets.stream().map(Dataset::datasourceId).distinct().toList());
        return page.map(row -> {
            DatasourceSummary source = sources.get(row.dataset().datasourceId());
            return DatasetResponse.Summary.from(row, source == null ? null : source.name(),
                    owners.get(row.dataset().ownerId()));
        });
    }

    /**
     * openapi {@code createTableDataset} (PRD US-30): 404 {@code DATASOURCE} → 403 {@code DATASOURCE_NOT_GRANTED} → 404
     * {@code TABLE} (not in the synced metadata, including never synced) → insert root and fields with the US-30
     * defaults in one transaction. Names are not unique (PRD §2.8).
     */
    @Transactional
    public DatasetResponse createTable(DatasetRequests.CreateTable request, CurrentUser actor) {
        DatasourceSummary source = datasources.findSummaries(List.of(request.datasourceId()))
                .get(request.datasourceId());
        if (source == null) {
            throw datasourceNotFound(null);
        }
        access.requireUsable(actor, source.id());
        SourceMetadata.Table table = metadata.findTable(request.datasourceId(), request.schema(), request.table())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, TABLE_NOT_SYNCED_MESSAGE,
                        new NotFoundDetails(NotFoundDetails.ResourceType.TABLE)));
        Dataset saved = insert(Dataset.newTable(request.name().strip(), request.description(), source.id(),
                table.schema(), table.name(), actor.id(), now()));
        List<DatasetField> initialFields = table.columns().stream()
                .map(c -> DatasetField.fromColumn(c.name(), c.ordinal(), c.dbType(), c.dataType(), c.tzAware()))
                .toList();
        if (!initialFields.isEmpty()) {
            fieldWriter.insert(saved.id(), initialFields);
        }
        List<DatasetField> savedFields = initialFields.isEmpty() ? List.of() : queries.fields(saved.id());
        audit.record(DatasetAudit.created(saved));
        log.info("dataset created id={} datasourceId={} fields={}", saved.id(), source.id(), savedFields.size());
        String ownerName = users.findDisplayNames(List.of(saved.ownerId())).get(saved.ownerId());
        return DatasetResponse.from(saved, savedFields, source.name(), source.kind(), ownerName, actor.role());
    }

    /** openapi {@code getDataset}: 404 → 403 {@code DATASOURCE_NOT_GRANTED}; every field, hidden ones too. */
    @Transactional(readOnly = true)
    public DatasetResponse get(long id, CurrentUser reader) {
        Dataset dataset = load(id);
        access.requireUsable(reader, dataset.datasourceId());
        return response(dataset, queries.fields(id), reader);
    }

    /**
     * openapi {@code updateDataset}: 404 → 403 not the owner → 403 {@code DATASOURCE_NOT_GRANTED} → 409
     * {@code VERSION_CONFLICT} → 400 field checks ({@link FieldChanges}) → root with the request's version, then the
     * fields by ID. {@code fields} left out keeps the fields; the version goes up either way.
     */
    @Transactional
    public DatasetResponse update(long id, DatasetRequests.Update request, CurrentUser actor) {
        Dataset current = load(id);
        ownership.requireCanModify(current, actor);
        access.requireUsable(actor, current.datasourceId());
        OptimisticLocks.requireVersion(request.version(), current.version());
        List<DatasetField> fields = queries.fields(id);
        List<DatasetField> changedFields = request.fields() == null ? null
                : FieldChanges.apply(fields, request.fields());
        Dataset changed = current.withSettings(request.name().strip(), request.description(), request.version(), now());
        Dataset saved = OptimisticLocks.save(() -> repository.save(changed), () -> queries.findVersion(id),
                NotFoundDetails.ResourceType.DATASET);
        if (changedFields != null) {
            fieldWriter.updateSettings(id, changedFields);
        }
        List<DatasetField> savedFields = changedFields != null ? changedFields : fields;
        audit.record(DatasetAudit.updated(current, saved, fields, savedFields));
        log.info("dataset updated id={} fieldsChanged={}", id, changedFields != null);
        return response(saved, savedFields, actor);
    }

    /**
     * openapi {@code deleteDataset}: 404 → 403 not the owner → 403 {@code DATASOURCE_NOT_GRANTED} → 409
     * {@code RESOURCE_IN_USE}. Charts, dashboard filters and reports that reference the dataset or its fields stop
     * it. The foreign keys do so for what no reference provider finds, and that 409 has no list (PRD US-72).
     */
    @Transactional
    public void delete(long id, CurrentUser actor) {
        // Lock before reading: of two concurrent deletes only one deletes and leaves an audit row, and the audited name
        // is the last one. It is the lock DELETE takes first anyway, so the order (root, then fields) stays.
        queries.lock(id);
        Dataset dataset = load(id);
        ownership.requireCanModify(dataset, actor);
        access.requireUsable(actor, dataset.datasourceId());
        references.requireUnreferenced(ReferencedType.DATASET, id, actor, IN_USE_MESSAGE);
        try {
            repository.deleteById(id);
        } catch (DataIntegrityViolationException e) {
            if (IntegrityViolations.isForeignKeyViolation(e, REFERRER_FOREIGN_KEYS)) {
                throw new ApiException(ErrorCode.RESOURCE_IN_USE, IN_USE_MESSAGE, ResourceInUseDetails.UNKNOWN,
                        Map.of(), e);
            }
            throw e;
        }
        audit.record(DatasetAudit.deleted(dataset));
        log.info("dataset deleted id={}", id);
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private Dataset insert(Dataset dataset) {
        try {
            return repository.save(dataset);
        } catch (DataIntegrityViolationException e) {
            if (IntegrityViolations.isForeignKeyViolation(e, OWNER_FOREIGN_KEY)) {
                throw new ApiException(ErrorCode.UNAUTHENTICATED, null, null, Map.of(), e);
            }
            if (IntegrityViolations.isForeignKeyViolation(e, DATASOURCE_FOREIGN_KEY)) {
                throw datasourceNotFound(e);
            }
            throw e;
        }
    }

    private Dataset load(long id) {
        return repository.findById(id).orElseThrow(DatasetService::notFound);
    }

    private static ApiException datasourceNotFound(Throwable cause) {
        return new ApiException(ErrorCode.NOT_FOUND, null, new NotFoundDetails(NotFoundDetails.ResourceType.DATASOURCE),
                Map.of(), cause);
    }

    private DatasetResponse response(Dataset dataset, List<DatasetField> fields, CurrentUser reader) {
        String ownerName = users.findDisplayNames(List.of(dataset.ownerId())).get(dataset.ownerId());
        DatasourceSummary source = datasources.findSummaries(List.of(dataset.datasourceId())).get(dataset.datasourceId());
        return DatasetResponse.from(dataset, fields, source == null ? null : source.name(),
                source == null ? null : source.kind(), ownerName, reader.role());
    }

    private Instant now() {
        // timestamptz keeps microseconds; truncating here makes the response equal to what a later read returns.
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, null, new NotFoundDetails(NotFoundDetails.ResourceType.DATASET));
    }
}
