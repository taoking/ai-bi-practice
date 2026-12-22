package org.aibi.dashboard;

import java.math.BigDecimal;
import java.util.List;

import org.aibi.common.persistence.JsonbValue;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Column {@code dashboard.filters} (数据模型 §3.10, §5.3): JSONB array of {@link DashboardFilter}, persisted through
 * the shared {@code JsonbConverters}.
 */
public record DashboardFiltersJson(@JsonValue List<DashboardFilter> items) implements JsonbValue {

    public DashboardFiltersJson {
        items = items == null ? List.of() : List.copyOf(items);
    }

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static DashboardFiltersJson of(List<DashboardFilter> items) {
        return new DashboardFiltersJson(items);
    }

    /**
     * Whether both hold the same filters in the same order, numeric default values compared by value. {@code equals}
     * is stricter: a default value is a {@code Long} or {@code BigDecimal} when just normalised, but may be an
     * {@code Integer} or have another scale when read back from the column.
     */
    boolean hasSameContentAs(DashboardFiltersJson other) {
        return comparable(items).equals(comparable(other.items));
    }

    private static List<DashboardFilter> comparable(List<DashboardFilter> filters) {
        return filters.stream()
                .map(f -> new DashboardFilter(f.id(), f.name(), f.type(), f.multiple(), f.datasetId(), f.fieldId(),
                        f.excludedChartIds(),
                        f.defaultValues().stream().map(DashboardFiltersJson::comparableValue).toList()))
                .toList();
    }

    private static Object comparableValue(Object value) {
        return value instanceof Number number ? new BigDecimal(number.toString()).stripTrailingZeros() : value;
    }
}
