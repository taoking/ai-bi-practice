package org.aibi.query.spec;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.aibi.common.type.DataType;
import org.aibi.query.spi.DatasetLookup;

/**
 * A chart spec that has passed R1～R19, paired with its dataset and resolved field definitions (架构 §2.6.1).
 *
 * <p>Carries each field's {@link DataType}, physical column name and display name so {@code SpecToIr} and
 * {@code QueryService} do not look up the dataset again, and {@code ChartService} can persist the normalized spec and
 * its referenced fields directly.
 */
public record ResolvedSpec(ChartSpec spec, DatasetLookup.Dataset dataset, Map<Long, DatasetLookup.Field> fieldsById) {

    public ResolvedSpec {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(dataset, "dataset");
        fieldsById = Map.copyOf(fieldsById);
    }

    public ChartType chartType() {
        return spec.chartType();
    }

    public long datasetId() {
        return spec.datasetId();
    }

    /** The resolved dataset field for {@code fieldId}; throws if it does not belong to this dataset. */
    public DatasetLookup.Field field(long fieldId) {
        DatasetLookup.Field field = fieldsById.get(fieldId);
        if (field == null) {
            throw new IllegalArgumentException("field " + fieldId + " is not in dataset " + dataset.id());
        }
        return field;
    }

    /** The {@link DataType} of {@code fieldId} in this dataset (架构 §2.6.1). */
    public DataType dataType(long fieldId) {
        return field(fieldId).dataType();
    }

    /** Distinct dataset field IDs referenced by {@link #spec()} (for {@code chart_field_usage}, US-72). */
    public Set<Long> referencedFieldIds() {
        return spec.referencedFieldIds();
    }
}
