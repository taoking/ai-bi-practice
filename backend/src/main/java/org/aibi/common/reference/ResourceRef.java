package org.aibi.common.reference;

import java.util.Objects;

/** One referrer in {@code details.references} (openapi {@code ResourceRef}, PRD US-72). */
public record ResourceRef(ResourceType type, long id, String name, long ownerId, String ownerName) {

    public ResourceRef {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(ownerName, "ownerName");
    }
}
