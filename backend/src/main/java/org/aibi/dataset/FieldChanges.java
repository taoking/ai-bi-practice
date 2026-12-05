package org.aibi.dataset;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.type.DataType;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spi.FieldRole;

/**
 * The business checks of {@code fields} in {@code PUT /api/datasets/{id}} (US-31, openapi {@code DatasetUpdateRequest},
 * {@code DatasetFieldUpdate}, 数据模型 §3.7), done after the version check because they need the stored fields:
 * <ul>
 *   <li>every field of the dataset exactly once: unknown ID {@code fields[i].id} {@code NOT_FOUND}, repeated ID
 *       {@code DUPLICATE}, missing fields {@code fields} {@code REQUIRED};</li>
 *   <li>{@code UNKNOWN} fields are dimensions only: {@code fields[i].role} {@code TYPE_MISMATCH};</li>
 *   <li>a measure needs an aggregation ({@code REQUIRED}) the type accepts ({@code TYPE_MISMATCH}); a dimension has
 *       none ({@code INVALID_VALUE}), all on {@code fields[i].defaultAggregation}.</li>
 * </ul>
 * All problems are reported together.
 */
final class FieldChanges {

    static final String NOT_FOUND = "NOT_FOUND";
    static final String DUPLICATE = "DUPLICATE";
    static final String TYPE_MISMATCH = "TYPE_MISMATCH";

    private FieldChanges() {
    }

    /**
     * @param current the stored fields
     * @return the stored fields with the requested settings, in the order of {@code current}; display names
     *         stripped (PRD §2.8)
     * @throws ValidationFailedException 400 {@code VALIDATION_FAILED} with every problem
     */
    static List<DatasetField> apply(List<DatasetField> current, List<DatasetRequests.FieldUpdate> updates) {
        Map<Long, DatasetField> byId = new LinkedHashMap<>();
        current.forEach(f -> byId.put(f.id(), f));
        Map<Long, DatasetField> changed = new LinkedHashMap<>();
        Set<Long> seen = new HashSet<>();
        List<FieldErrorItem> errors = new ArrayList<>();
        for (int i = 0; i < updates.size(); i++) {
            DatasetRequests.FieldUpdate update = updates.get(i);
            String path = "fields[" + i + "]";
            DatasetField field = byId.get(update.id());
            if (field == null) {
                errors.add(new FieldErrorItem(path + ".id", NOT_FOUND, "数据集里没有这个字段"));
                continue;
            }
            if (!seen.add(update.id())) {
                errors.add(new FieldErrorItem(path + ".id", DUPLICATE, "同一个字段出现了多次"));
                continue;
            }
            checkRole(field.dataType(), update, path, errors);
            changed.put(field.id(), field.withSettings(update.displayName().strip(), update.role(),
                    update.defaultAggregation(), update.hidden(), update.description()));
        }
        List<String> missing = byId.values().stream().filter(f -> !seen.contains(f.id()))
                .map(DatasetField::columnName).toList();
        if (!missing.isEmpty()) {
            errors.add(new FieldErrorItem("fields", FieldErrorItem.REQUIRED,
                    "须包含数据集的每个字段，缺少：" + String.join("、", missing)));
        }
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
        return current.stream().map(f -> changed.get(f.id())).toList();
    }

    private static void checkRole(DataType type, DatasetRequests.FieldUpdate update, String path,
            List<FieldErrorItem> errors) {
        Aggregation aggregation = update.defaultAggregation();
        if (update.role() == FieldRole.DIMENSION) {
            if (aggregation != null) {
                errors.add(new FieldErrorItem(path + ".defaultAggregation", FieldErrorItem.INVALID_VALUE,
                        "维度没有默认聚合"));
            }
            return;
        }
        if (type == DataType.UNKNOWN) {
            errors.add(new FieldErrorItem(path + ".role", TYPE_MISMATCH, "未知类型的字段只能作维度"));
        } else if (aggregation == null) {
            errors.add(new FieldErrorItem(path + ".defaultAggregation", FieldErrorItem.REQUIRED, "度量须选择默认聚合"));
        } else if (!aggregation.accepts(type)) {
            errors.add(new FieldErrorItem(path + ".defaultAggregation", TYPE_MISMATCH,
                    "默认聚合 " + aggregation + " 不能用于 " + type + " 类型的字段"));
        }
    }
}
