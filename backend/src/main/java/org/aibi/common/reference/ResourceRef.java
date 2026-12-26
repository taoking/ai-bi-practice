package org.aibi.common.reference;

import java.util.Objects;

/** One referrer in {@code details.references} (openapi {@code ResourceRef}, PRD US-72, 按人可见范围设计 §6.4). */
public record ResourceRef(
        ResourceType type,
        long id,
        String name,
        long ownerId,
        String ownerName,
        boolean accessible) {

    public ResourceRef {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(ownerName, "ownerName");
    }
}
