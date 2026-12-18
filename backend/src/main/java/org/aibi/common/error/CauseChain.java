package org.aibi.common.error;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

public final class CauseChain {

    private CauseChain() {
    }

    /** Returns the first non-null result from the outer exception inward, visiting each instance at most once. */
    public static <T> Optional<T> first(Throwable error, Function<Throwable, T> extract) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = error; t != null && seen.add(t); t = t.getCause()) {
            T result = extract.apply(t);
            if (result != null) {
                return Optional.of(result);
            }
        }
        return Optional.empty();
    }
}
