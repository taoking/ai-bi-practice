package org.aibi.dashboard;

import java.util.List;

import org.aibi.common.persistence.JsonbValue;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Column {@code dashboard.layout} (数据模型 §3.10, §5.2): JSONB array of {@link DashboardLayoutItem}, persisted through
 * the shared {@code JsonbConverters}.
 */
public record DashboardLayoutJson(@JsonValue List<DashboardLayoutItem> items) implements JsonbValue {

    public DashboardLayoutJson {
        items = items == null ? List.of() : List.copyOf(items);
    }

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static DashboardLayoutJson of(List<DashboardLayoutItem> items) {
        return new DashboardLayoutJson(items);
    }
}
