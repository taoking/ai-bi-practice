package org.aibi.common.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Optional;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.VersionConflictDetails;
import org.aibi.common.error.VersionConflictException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;

/** 架构 §2.5.6; the JdbcClient path against PostgreSQL is in {@code PersistenceHelpersIT}. */
class OptimisticLocksTest {

    @Test
    void sameVersionPasses() {
        assertThatCode(() -> OptimisticLocks.requireVersion(4, 4)).doesNotThrowAnyException();
    }

    @Test
    void differentVersionIsAConflictCarryingTheCurrentVersion() {
        assertThatThrownBy(() -> OptimisticLocks.requireVersion(3, 4))
                .isInstanceOfSatisfying(VersionConflictException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.VERSION_CONFLICT);
                    assertThat(e.currentVersion()).isEqualTo(4);
                    assertThat(e.details()).isEqualTo(new VersionConflictDetails(4));
                    assertThat(e.getMessage()).isEqualTo("该内容已被其他人修改");
                });
    }

    @Test
    void saveReturnsTheSavedEntity() {
        assertThat(OptimisticLocks.save(() -> "saved", Optional::empty, NotFoundDetails.ResourceType.DATASET))
                .isEqualTo("saved");
    }

    @Test
    void saveTranslatesSpringDataJdbcConflicts() {
        OptimisticLockingFailureException failure = new OptimisticLockingFailureException("version mismatch");

        assertThatThrownBy(() -> OptimisticLocks.save(() -> {
            throw failure;
        }, () -> Optional.of(9L), NotFoundDetails.ResourceType.DATASET))
                .isInstanceOfSatisfying(VersionConflictException.class, e -> {
                    assertThat(e.currentVersion()).isEqualTo(9);
                    assertThat(e.getCause()).isSameAs(failure);
                });
    }

    @Test
    void saveOfADeletedRowIsNotFound() {
        assertThatThrownBy(() -> OptimisticLocks.save(() -> {
            throw new OptimisticLockingFailureException("gone");
        }, Optional::empty, NotFoundDetails.ResourceType.DASHBOARD))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
                    assertThat(e.details()).isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.DASHBOARD));
                });
    }

    @Test
    void updatedRowNeedsNoLookup() {
        assertThatCode(() -> OptimisticLocks.requireUpdated(1, () -> {
            throw new AssertionError("must not look up the version");
        }, NotFoundDetails.ResourceType.CHART)).doesNotThrowAnyException();
    }
}
