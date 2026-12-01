package org.aibi.common.reference;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * {@code details} of {@code RESOURCE_IN_USE} (openapi {@code ResourceInUseDetails}, PRD US-72).
 *
 * @param references at most 50 referrers; {@code null} (left out) when a foreign key caught the delete and the
 *                   referrers are unknown
 * @param total      all referrers; 0 for the foreign-key fallback
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ResourceInUseDetails(List<ResourceRef> references, long total) {

    /** The foreign-key fallback: no list, total unknown (US-72, 架构 §2.5.4). */
    public static final ResourceInUseDetails UNKNOWN = new ResourceInUseDetails(null, 0);
}
