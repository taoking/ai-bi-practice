package org.aibi.common.error;

/**
 * {@code details} of {@code DUPLICATE_NAME} (openapi.yaml {@code DuplicateNameDetails}): which field collided,
 * {@code username} for users, {@code name} for data sources.
 */
public record DuplicateNameDetails(String field) {

    public static final DuplicateNameDetails USERNAME = new DuplicateNameDetails("username");
    public static final DuplicateNameDetails NAME = new DuplicateNameDetails("name");
}
