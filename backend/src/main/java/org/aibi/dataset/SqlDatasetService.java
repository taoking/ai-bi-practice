package org.aibi.dataset;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.persistence.IntegrityViolations;
import org.aibi.common.persistence.OptimisticLocks;
import org.aibi.common.reference.ReferenceRegistry;
import org.aibi.common.reference.ReferencedType;
import org.aibi.common.reference.References;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.reference.ResourceType;
import org.aibi.common.security.CurrentUser;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceSummary;
import org.aibi.query.QueryService;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.request.SqlDryRunQuery;
import org.aibi.query.request.SqlFieldInferenceQuery;
import org.aibi.query.result.InferredSql;
import org.aibi.query.result.QueryResult;
import org.aibi.query.spi.DatasetKind;
import org.aibi.user.api.UserDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * SQL datasets (PRD US-33, US-34, US-19; openapi {@code createSqlDataset}, {@code dryRunSql},
 * {@code updateDatasetSql}). All endpoints are {@code @AdminOnly} on the controller.
 *
 * <p>External datasource queries (dry-run and field inference) run outside any metadata DB transaction so slow user
 * queries never hold a metadata connection (架构 §2.6.1). Metadata persistence runs inside a short
 * {@link TransactionTemplate} transaction following 数据模型 §1.1 (root first, then fields), which also adds the audit
 * row, as described in {@link DatasetService}.
 */
@Service
public class SqlDatasetService {

    private static final Logger log = LoggerFactory.getLogger(SqlDatasetService.class);

    static final String NOT_SQL_DATASET_MESSAGE = "只有 SQL 数据集可以修改 SQL";
    static final String FIELD_IN_USE_MESSAGE = "修改会删掉正在被引用的字段，请保留这些列或先移除相关引用";
    private static final String OWNER_FOREIGN_KEY = "fk_dataset_owner_id";
    private static final String DATASOURCE_FOREIGN_KEY = "fk_dataset_datasource_id";
    static final Set<String> FIELD_REFERRER_FOREIGN_KEYS = Set.of(
            "fk_chart_field_usage_field_id", "fk_dashboard_filter_usage_field", "fk_report_field_usage_field");
    /** MySQL ER_DUP_FIELDNAME: duplicate column name in a derived table ({@code SELECT * FROM (SELECT 1 a, 2 a) t}). */
    private static final int MYSQL_DUPLICATE_COLUMN_ERROR = 1060;

    private final DatasetRepository repository;
    private final DatasetQueries queries;
    private final DatasetFieldWriter fieldWriter;
    private final DatasourceCatalog datasources;
    private final UserDirectory users;
    private final QueryService queryService;
    private final ReferenceRegistry references;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final AuditRecorder audit;

    SqlDatasetService(DatasetRepository repository, DatasetQueries queries, DatasetFieldWriter fieldWriter,
            DatasourceCatalog datasources, UserDirectory users, QueryService queryService,
            ReferenceRegistry references, TransactionTemplate transactions, Clock clock,
            AuditRecorder audit) {
        this.repository = repository;
        this.queries = queries;
        this.fieldWriter = fieldWriter;
        this.datasources = datasources;
        this.users = users;
        this.queryService = queryService;
        this.references = references;
        this.transactions = transactions;
        this.clock = clock;
        this.audit = audit;
    }

    /** openapi {@code dryRunSql}: validates SQL and returns up to 100 rows without saving anything. */
    public QueryResult dryRun(DatasetRequests.SqlDryRun request, CurrentUser actor) {
        return queryService.run(new SqlDryRunQuery(request.datasourceId(), request.sql()),
                new QueryContext(actor.id(), actor.role(), QueryEntry.SQL_DRY_RUN));
    }

    /**
     * openapi {@code createSqlDataset}: validates SQL &amp; infers columns on the datasource outside any metadata
     * transaction, checks column names, then inserts the dataset root and default fields atomically.
     */
    public DatasetResponse create(DatasetRequests.CreateSql request, CurrentUser actor) {
        InferredSql inferred = inferAndValidateColumns(request.datasourceId(), request.sql(), actor);
        return transactions.execute(status -> {
            DatasourceSummary source = datasources.findSummaries(List.of(request.datasourceId()))
                    .get(request.datasourceId());
            if (source == null) {
                throw datasourceNotFound(null);
            }
            Dataset saved = insert(Dataset.newSql(request.name().strip(), request.description(), source.id(),
                    inferred.normalizedSql(), actor.id(), now()));
            List<DatasetField> initialFields = inferred.columns().stream()
                    .map(c -> DatasetField.fromColumn(c.columnName(), c.ordinal(), c.dbType(), c.dataType(),
                            c.tzAware()))
                    .toList();
            fieldWriter.insert(saved.id(), initialFields);
            List<DatasetField> savedFields = queries.fields(saved.id());
            audit.record(DatasetAudit.created(saved));
            log.info("sql dataset created id={} datasourceId={} fields={}", saved.id(), source.id(),
                    savedFields.size());
            String ownerName = users.findDisplayNames(List.of(saved.ownerId())).get(saved.ownerId());
            return DatasetResponse.from(saved, savedFields, source.name(), source.kind(), ownerName, actor.role());
        });
    }

    /**
     * openapi {@code updateDatasetSql}: 404 → not SQL dataset (400 {@code INVALID_VALUE}) → 409
     * {@code VERSION_CONFLICT} → SQL guard &amp; field inference (422 / 400 {@code COLUMN_NAME_INVALID} / 502-504) →
     * transactional field alignment, reference check (422 {@code DATASET_FIELD_IN_USE}), root update and field writes.
     */
    public DatasetResponse updateSql(long id, DatasetRequests.UpdateSql request, CurrentUser actor) {
        Dataset initial = load(id);
        if (initial.kind() != DatasetKind.SQL) {
            throw new ValidationFailedException(List.of(
                    new FieldErrorItem("sql", FieldErrorItem.INVALID_VALUE, NOT_SQL_DATASET_MESSAGE)));
        }
        OptimisticLocks.requireVersion(request.version(), initial.version());

        InferredSql inferred = inferAndValidateColumns(initial.datasourceId(), request.sql(), actor);

        return transactions.execute(status -> {
            Dataset current = load(id);
            if (current.kind() != DatasetKind.SQL) {
                throw new ValidationFailedException(List.of(
                        new FieldErrorItem("sql", FieldErrorItem.INVALID_VALUE, NOT_SQL_DATASET_MESSAGE)));
            }
            OptimisticLocks.requireVersion(request.version(), current.version());

            List<DatasetField> existingFields = queries.fields(id);
            SqlFieldAlignment.Plan plan = SqlFieldAlignment.align(existingFields, inferred.columns());

            if (!plan.removed().isEmpty()) {
                checkFieldReferences(plan.removed(), actor);
            }

            // Root write first (locks the root row and enforces optimistic locking, 数据模型 §1.1).
            Dataset changed = current.withSql(inferred.normalizedSql(), request.version(), now());
            Dataset saved = OptimisticLocks.save(() -> repository.save(changed), () -> queries.findVersion(id),
                    NotFoundDetails.ResourceType.DATASET);

            if (!plan.removed().isEmpty()) {
                List<Long> removedIds = plan.removed().stream().map(DatasetField::id).toList();
                try {
                    fieldWriter.deleteByIds(id, removedIds);
                } catch (DataIntegrityViolationException e) {
                    if (IntegrityViolations.isForeignKeyViolation(e, FIELD_REFERRER_FOREIGN_KEYS)) {
                        // Concurrency fallback: a chart, filter or report referenced a disappearing field between check and delete.
                        List<DatasetFieldInUseDetails.FieldRef> fieldRefs = plan.removed().stream()
                                .map(f -> new DatasetFieldInUseDetails.FieldRef(f.id(), f.columnName())).toList();
                        throw new ApiException(ErrorCode.DATASET_FIELD_IN_USE, FIELD_IN_USE_MESSAGE,
                                new DatasetFieldInUseDetails(fieldRefs, List.of(), 0), Map.of(), e);
                    }
                    throw e;
                }
            }
            if (!plan.retained().isEmpty()) {
                fieldWriter.updateSchema(id, plan.retained());
            }
            if (!plan.added().isEmpty()) {
                fieldWriter.insert(id, plan.added());
            }

            List<DatasetField> updatedFields = queries.fields(id);
            audit.record(DatasetAudit.sqlUpdated(current, saved, plan.added().size(), plan.removed().size()));
            log.info("sql dataset updated id={} retained={} added={} removed={}", id, plan.retained().size(),
                    plan.added().size(), plan.removed().size());
            String ownerName = users.findDisplayNames(List.of(saved.ownerId())).get(saved.ownerId());
            DatasourceSummary source = datasources.findSummaries(List.of(saved.datasourceId()))
                    .get(saved.datasourceId());
            return DatasetResponse.from(saved, updatedFields, source == null ? null : source.name(),
                    source == null ? null : source.kind(), ownerName, actor.role());
        });
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private InferredSql inferAndValidateColumns(long datasourceId, String sql, CurrentUser actor) {
        InferredSql inferred;
        try {
            inferred = queryService.inferSqlColumns(new SqlFieldInferenceQuery(datasourceId, sql),
                    new QueryContext(actor.id(), actor.role(), QueryEntry.SQL_FIELD_INFERENCE));
        } catch (ApiException e) {
            if (isMysqlDuplicateColumn(e)) {
                throw SqlFieldAlignment.columnNameInvalid("查询结果存在重复的列名，请使用 AS 为列添加唯一别名");
            }
            throw e;
        }
        SqlFieldAlignment.validateColumns(inferred.columns(), inferred.kind());
        return inferred;
    }

    private void checkFieldReferences(List<DatasetField> removed, CurrentUser actor) {
        record RefKey(ResourceType type, long id) {
        }

        List<DatasetFieldInUseDetails.FieldRef> fieldRefs = new ArrayList<>();
        Map<RefKey, ResourceRef> mergedRefs = new LinkedHashMap<>();
        long registryOverflow = 0;

        for (DatasetField field : removed) {
            References found = references.find(ReferencedType.DATASET_FIELD, field.id(), actor);
            if (!found.isEmpty()) {
                // The removed fields are already in their original ordinal order.
                fieldRefs.add(new DatasetFieldInUseDetails.FieldRef(field.id(), field.columnName()));
                for (ResourceRef ref : found.references()) {
                    mergedRefs.putIfAbsent(new RefKey(ref.type(), ref.id()), ref);
                }
                registryOverflow += Math.max(0, found.total() - found.references().size());
            }
        }

        if (fieldRefs.isEmpty()) {
            return;
        }

        List<ResourceRef> sortedRefs = new ArrayList<>(mergedRefs.values());
        sortedRefs.sort(Comparator.comparing(ResourceRef::type).thenComparingLong(ResourceRef::id));
        long total = mergedRefs.size() + registryOverflow;
        if (registryOverflow > 0 && fieldRefs.size() > 1) {
            // Per-field totals cannot tell whether an omitted referrer also uses another field.
            long distinctTotal = references.countDistinctFieldReferrers(
                    fieldRefs.stream().map(DatasetFieldInUseDetails.FieldRef::fieldId).toList());
            // A concurrent removal may make a later count smaller than the refs already observed.
            total = Math.max(mergedRefs.size(), distinctTotal);
        }
        List<ResourceRef> limitedRefs = sortedRefs.size() > ReferenceRegistry.LIMIT
                ? sortedRefs.subList(0, ReferenceRegistry.LIMIT)
                : sortedRefs;

        throw new ApiException(ErrorCode.DATASET_FIELD_IN_USE, FIELD_IN_USE_MESSAGE,
                new DatasetFieldInUseDetails(fieldRefs, limitedRefs, total));
    }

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

    private static boolean isMysqlDuplicateColumn(ApiException e) {
        if (e.code() != ErrorCode.QUERY_FAILED) {
            return false;
        }
        for (Throwable t = e.getCause(); t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getErrorCode() == MYSQL_DUPLICATE_COLUMN_ERROR) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
