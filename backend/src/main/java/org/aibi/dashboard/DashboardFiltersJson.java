package org.aibi.dashboard;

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
}
