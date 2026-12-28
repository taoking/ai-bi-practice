package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Set;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.reference.ResourceType;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.dataset.api.DatasetDirectory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Who may see a report (架构 §2.18.1) and who may see error details (架构 §2.15.6). */
class ReportAccessTest {

    @Test
    void theCasesAreEveryCombinationOnce() {
        assertThat(VisibilityCase.ALL.stream()
                .map(c -> List.of(c.role(), c.owner(), c.onList(), c.visibility())).distinct()).hasSize(3 * 2 * 2 * 3);
    }

    @ParameterizedTest
    @MethodSource("org.aibi.report.VisibilityCase#all")
    void canSee(VisibilityCase c) {
        assertThat(ReportAccess.canSee(new CurrentUser(7, c.role()), c.visibility(), c.owner() ? 7 : 8, c.onList()))
                .isEqualTo(c.visible());
    }

    /** The answer names neither the report nor whether it is a draft. */
    @ParameterizedTest
    @MethodSource("org.aibi.report.VisibilityCase#all")
    void requireVisibleRefusesDraftsAndListsAlike(VisibilityCase c) {
        ApiException refused = catchThrowableOfType(ApiException.class, () -> ReportAccess.requireVisible(
                new CurrentUser(7, c.role()), 42, c.visibility(), c.owner() ? 7 : 8, c.onList(), null));

        if (c.visible()) {
            assertThat(refused).isNull();
        } else {
            assertThat(refused.code()).isEqualTo(ErrorCode.RESOURCE_NOT_VISIBLE);
            assertThat(refused.getMessage()).isEqualTo("你没有权限查看这份报表");
            assertThat(refused.details()).isNull();
        }
    }

    /** openapi {@code VisibleUserCount}; being on the list makes no difference. */
    @ParameterizedTest
    @MethodSource("org.aibi.report.VisibilityCase#all")
    void seesUserCount(VisibilityCase c) {
        boolean manages = c.role() == Role.ADMIN || (c.role() == Role.EDITOR && c.owner());
        assertThat(ReportAccess.seesUserCount(new CurrentUser(7, c.role()), c.visibility(), c.owner() ? 7 : 8))
                .isEqualTo(manages && c.visibility() == ReportVisibility.SPECIFIC_USERS);
    }

    @ParameterizedTest
    @MethodSource("org.aibi.report.VisibilityCase#all")
    void toResourceRefMasksInvisibleReportsWithoutLeakingStatus(VisibilityCase c) {
        long ownerId = c.owner() ? 7 : 8;
        ResourceRef ref = ReportAccess.toResourceRef(new CurrentUser(7, c.role()), 42L, "机密财务报表", c.visibility(),
                ownerId, "所有者姓名", c.onList());

        assertThat(ref.type()).isEqualTo(ResourceType.REPORT);
        assertThat(ref.id()).isEqualTo(42L);
        assertThat(ref.ownerId()).isEqualTo(ownerId);
        assertThat(ref.ownerName()).isEqualTo("所有者姓名");
        assertThat(ref.accessible()).isEqualTo(c.visible());
        if (c.visible()) {
            assertThat(ref.name()).isEqualTo("机密财务报表");
        } else {
            assertThat(ref.name()).isEqualTo("（无权查看的报表）");
            assertThat(ref.name()).doesNotContain("机密", "未发布");
        }
    }

    @Test
    void toResourceRefNormalizesNullOwnerNameToEmptyString() {
        ResourceRef ref = ReportAccess.toResourceRef(new CurrentUser(7, Role.EDITOR), 9L, "Draft",
                ReportVisibility.UNPUBLISHED, 8L, null, true);
        assertThat(ref.ownerName()).isEmpty();
        assertThat(ref.accessible()).isFalse();
        assertThat(ref.name()).isEqualTo(ReportAccess.MASKED_NAME);
    }

    @Test
    void seesDetailsDefaultsToFalseAndAllowsOnlyAdminOrFullyGrantedOwner() {
        DatasetDirectory datasets = mock(DatasetDirectory.class);
        List<Long> used = List.of(10L, 20L);

        // ADMIN always sees details without checking dataset grants.
        assertThat(ReportAccess.seesDetails(new CurrentUser(1, Role.ADMIN), 99, used, datasets)).isTrue();
        verifyNoInteractions(datasets);

        // VIEWER (even if recorded as owner) and non-owner EDITOR never see details.
        assertThat(ReportAccess.seesDetails(new CurrentUser(7, Role.VIEWER), 7, used, datasets)).isFalse();
        assertThat(ReportAccess.seesDetails(new CurrentUser(8, Role.EDITOR), 7, used, datasets)).isFalse();
        verifyNoInteractions(datasets);

        // Owner EDITOR with no datasets sees details.
        CurrentUser owner = new CurrentUser(7, Role.EDITOR);
        assertThat(ReportAccess.seesDetails(owner, 7, List.of(), datasets)).isTrue();
        verifyNoInteractions(datasets);

        // Owner EDITOR needs grants for every involved dataset.
        when(datasets.findUsable(owner, used)).thenReturn(Set.of(10L));
        assertThat(ReportAccess.seesDetails(owner, 7, used, datasets)).isFalse();

        when(datasets.findUsable(owner, used)).thenReturn(Set.of(10L, 20L));
        assertThat(ReportAccess.seesDetails(owner, 7, used, datasets)).isTrue();
    }
}
