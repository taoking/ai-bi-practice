package org.aibi.dataset;

import java.util.Optional;

import org.aibi.query.spi.DatasetLookup;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** {@link DatasetLookup} on {@code dataset} / {@code dataset_field} (架构 §2.3): the stored definition, as is. */
@Component
class DatasetLookupImpl implements DatasetLookup {

    private final DatasetRepository repository;
    private final DatasetQueries queries;

    DatasetLookupImpl(DatasetRepository repository, DatasetQueries queries) {
        this.repository = repository;
        this.queries = queries;
    }

    /**
     * Root and fields in one read-only transaction, so they belong to the same version. (Inside this class
     * {@code Dataset} would mean the lookup's record, hence the qualified names.)
     */
    @Override
    @Transactional(readOnly = true)
    public Optional<DatasetLookup.Dataset> find(long datasetId) {
        return repository.findById(datasetId).map(d -> new DatasetLookup.Dataset(d.id(), d.datasourceId(), d.kind(),
                d.sourceSchema(), d.sourceTable(), d.sqlText(), queries.fields(datasetId).stream()
                        .map(f -> new DatasetLookup.Field(f.id(), f.columnName(), f.ordinal(), f.dataType(), f.tzAware(),
                                f.displayName(), f.role(), f.defaultAggregation(), f.hidden()))
                        .toList()));
    }
}
