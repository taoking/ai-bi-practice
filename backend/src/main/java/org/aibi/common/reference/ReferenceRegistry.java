package org.aibi.common.reference;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.CurrentUser;
import org.springframework.stereotype.Component;

/**
 * Collects the referrers of a resource from every {@link ReferenceProvider} (架构 §2.3, 数据模型 §6, PRD US-72,
 * 按人可见范围设计 §6.4): totals are added up, lists are concatenated by {@link ResourceType} order (then ID ascending)
 * and cut to {@value #LIMIT} entries.
 */
@Component
public class ReferenceRegistry {

    /** At most this many referrers in {@code details.references} (PRD US-72). */
    public static final int LIMIT = 50;

    private final List<ReferenceProvider> providers;

    public ReferenceRegistry(List<ReferenceProvider> providers) {
        this.providers = List.copyOf(providers);
    }

    public References find(ReferencedType type, long id, CurrentUser viewer) {
        Objects.requireNonNull(viewer, "viewer");
        List<ResourceRef> all = new ArrayList<>();
        long total = 0;
        for (ReferenceProvider provider : providers) {
            if (provider.referencedType() == type) {
                References found = provider.find(id, LIMIT, viewer);
                all.addAll(found.references());
                total += found.total();
            }
        }
        all.sort(Comparator.comparing(ResourceRef::type).thenComparingLong(ResourceRef::id));
        return new References(all.size() > LIMIT ? all.subList(0, LIMIT) : all, total);
    }

    /** Counts each referrer once across the fields. Dataset field providers cover disjoint resource types. */
    public long countDistinctFieldReferrers(List<Long> fieldIds) {
        if (fieldIds.isEmpty()) {
            return 0;
        }
        long total = 0;
        for (ReferenceProvider provider : providers) {
            if (provider instanceof DatasetFieldReferenceProvider fieldProvider) {
                total += fieldProvider.countDistinctReferrers(fieldIds);
            }
        }
        return total;
    }

    /**
     * 409 {@code RESOURCE_IN_USE} with {@code details.references} and {@code details.total} when anything still
     * references the resource.
     *
     * @param message the client-facing message, e.g. what to do instead; {@code null} for the default
     */
    public void requireUnreferenced(ReferencedType type, long id, CurrentUser viewer, String message) {
        References found = find(type, id, viewer);
        if (!found.isEmpty()) {
            throw new ApiException(ErrorCode.RESOURCE_IN_USE, message,
                    new ResourceInUseDetails(found.references(), found.total()));
        }
    }
}
