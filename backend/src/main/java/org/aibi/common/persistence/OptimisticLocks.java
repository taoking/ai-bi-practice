package org.aibi.common.persistence;

import java.util.Optional;
import java.util.function.Supplier;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.VersionConflictException;
import org.springframework.dao.OptimisticLockingFailureException;

/**
 * Optimistic locking of PRD §2.7 / ADR-005 rule 5 / 架构 §2.5.6. An update method looks like:
 *
 * <pre>{@code
 * Chart chart = repository.findById(id).orElseThrow(...);            // 404
 * ownership.requireCanModify(chart, user);                           // 403
 * OptimisticLocks.requireVersion(request.version(), chart.version()); // 409, fast path
 * ...business checks...                                              // 409 / 422
 * OptimisticLocks.save(() -> repository.save(chart.with(request).withVersion(request.version())),
 *         () -> queries.findVersion(id), ResourceType.CHART);         // 409 when a concurrent update won
 * }</pre>
 *
 * <p>Every conflict ends as {@link VersionConflictException} with {@code details.currentVersion}. When the
 * row is gone by the time the current version is read, the resource was deleted concurrently: 404.
 */
public final class OptimisticLocks {

    private OptimisticLocks() {
    }

    /** Fast check before any write: the request must carry the version just read. */
    public static void requireVersion(long requested, long current) {
        if (requested != current) {
            throw new VersionConflictException(current);
        }
    }

    /**
     * For {@code UPDATE ... SET ..., version = version + 1 WHERE id = ? AND version = ?} through
     * {@code JdbcClient}: zero affected rows means the version moved on, or the row is gone.
     *
     * @param currentVersion reads the row's version now; empty when the row no longer exists
     */
    public static void requireUpdated(int affectedRows, Supplier<Optional<Long>> currentVersion,
            NotFoundDetails.ResourceType resourceType) {
        if (affectedRows == 0) {
            throw conflict(currentVersion, resourceType, null);
        }
    }

    /**
     * Runs a Spring Data JDBC save and turns its {@link OptimisticLockingFailureException} into
     * {@link VersionConflictException} (or 404 when the row was deleted).
     */
    public static <T> T save(Supplier<T> save, Supplier<Optional<Long>> currentVersion,
            NotFoundDetails.ResourceType resourceType) {
        try {
            return save.get();
        } catch (OptimisticLockingFailureException e) {
            throw conflict(currentVersion, resourceType, e);
        }
    }

    private static ApiException conflict(Supplier<Optional<Long>> currentVersion,
            NotFoundDetails.ResourceType resourceType, Throwable cause) {
        Optional<Long> current = currentVersion.get();
        if (current.isPresent()) {
            return new VersionConflictException(current.get(), cause);
        }
        return new ApiException(ErrorCode.NOT_FOUND, null, new NotFoundDetails(resourceType));
    }
}
