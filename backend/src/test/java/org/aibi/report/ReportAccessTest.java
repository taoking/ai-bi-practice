package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Set;

import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.dataset.api.DatasetDirectory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Who may see a report (架构 §2.15.2) and who may see error details (架构 §2.15.6). */
class ReportAccessTest {

    @ParameterizedTest
    @CsvSource({
            "ADMIN,  false, UNPUBLISHED, true",
            "ADMIN,  true,  UNPUBLISHED, true",
            "EDITOR, false, UNPUBLISHED, false",
            "EDITOR, true,  UNPUBLISHED, true",
            "VIEWER, false, UNPUBLISHED, false",
            "VIEWER, true,  UNPUBLISHED, false",
            "ADMIN,  false, ALL_USERS,   true",
            "ADMIN,  true,  ALL_USERS,   true",
            "EDITOR, false, ALL_USERS,   true",
            "EDITOR, true,  ALL_USERS,   true",
            "VIEWER, false, ALL_USERS,   true",
            "VIEWER, true,  ALL_USERS,   true"})
    void canSee(Role role, boolean owner, ReportVisibility visibility, boolean expected) {
        assertThat(ReportAccess.canSee(new CurrentUser(7, role), visibility, owner ? 7 : 8)).isEqualTo(expected);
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
