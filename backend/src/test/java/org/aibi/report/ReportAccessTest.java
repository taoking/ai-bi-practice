package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;

import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Who may see a report (架构 §2.15.2). {@code ReportIT} sends the same cases to the list and to the detail. */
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
}
