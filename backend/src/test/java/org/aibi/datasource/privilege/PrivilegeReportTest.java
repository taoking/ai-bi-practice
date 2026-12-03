package org.aibi.datasource.privilege;

import static org.assertj.core.api.Assertions.assertThat;

import org.aibi.datasource.privilege.PrivilegeFinding.Code;
import org.junit.jupiter.api.Test;

/** US-12: four levels, at most 20 findings, the level only goes up; versions below PG 13 are UNKNOWN. */
class PrivilegeReportTest {

    @Test
    void levelIsTheMostSevereFindingEvenBeyondTheLimit() {
        PrivilegeReport.Builder builder = new PrivilegeReport.Builder();
        for (int i = 0; i < 25; i++) {
            builder.add(PrivilegeLevel.WRITABLE, Code.TABLE_WRITE, "t" + i);
        }
        assertThat(builder.remaining()).isEqualTo(1);
        builder.add(PrivilegeLevel.SUPERUSER, Code.FUNCTION_EXECUTE, "late");

        PrivilegeReport report = builder.build();

        assertThat(report.level()).isEqualTo(PrivilegeLevel.SUPERUSER);
        assertThat(report.findings()).hasSize(PrivilegeReport.MAX_FINDINGS);
    }

    @Test
    void severityOrder() {
        assertThat(PrivilegeLevel.READ_ONLY.max(PrivilegeLevel.WRITABLE)).isEqualTo(PrivilegeLevel.WRITABLE);
        assertThat(PrivilegeLevel.WRITABLE.max(PrivilegeLevel.UNKNOWN)).isEqualTo(PrivilegeLevel.UNKNOWN);
        assertThat(PrivilegeLevel.SUPERUSER.max(PrivilegeLevel.UNKNOWN)).isEqualTo(PrivilegeLevel.SUPERUSER);
        assertThat(new PrivilegeReport.Builder().build().level()).isEqualTo(PrivilegeLevel.READ_ONLY);
    }

    @Test
    void serversOlderThanPg13AreUnknownWithoutRunningAnyCheck() {
        // A null connection proves nothing is executed.
        PrivilegeReport report = new PostgresPrivilegeInspector().inspect(null, "12.15", 120015);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.UNKNOWN);
        assertThat(report.findings()).extracting(PrivilegeFinding::code).containsExactly(Code.VERSION_UNSUPPORTED);
    }
}
