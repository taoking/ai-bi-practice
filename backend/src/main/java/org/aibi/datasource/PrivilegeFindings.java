package org.aibi.datasource;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import org.aibi.common.persistence.JsonbValue;
import org.aibi.datasource.privilege.PrivilegeFinding;

/**
 * Column {@code datasource.privilege_findings} (数据模型 §5.4): a JSON array of {@code {code, message}}, at most 20.
 * Stored through the shared jsonb converters.
 */
public record PrivilegeFindings(@JsonValue List<PrivilegeFinding> items) implements JsonbValue {

    public static final PrivilegeFindings NONE = new PrivilegeFindings(List.of());

    public PrivilegeFindings {
        items = List.copyOf(items);
    }

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    static PrivilegeFindings of(List<PrivilegeFinding> items) {
        return new PrivilegeFindings(items == null ? List.of() : items);
    }
}
