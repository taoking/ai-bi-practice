package org.aibi.common.reference;

import java.util.List;

/**
 * Referrers of one resource: the first ones (by type, then ID ascending) and the total count (数据模型 §6).
 *
 * @param references at most the requested limit
 * @param total      all referrers, also those beyond the limit
 */
public record References(List<ResourceRef> references, long total) {

    public static final References NONE = new References(List.of(), 0);

    public References {
        references = List.copyOf(references);
    }

    public boolean isEmpty() {
        return total == 0;
    }
}
