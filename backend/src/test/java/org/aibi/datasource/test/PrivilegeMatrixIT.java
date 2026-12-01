package org.aibi.datasource.test;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import org.aibi.datasource.connect.DatasourceProperties;
import org.aibi.datasource.connect.DriverDataSourceFactory;
import org.aibi.datasource.privilege.PostgresPrivilegeInspector;
import org.aibi.datasource.privilege.PrivilegeFinding;
import org.aibi.datasource.privilege.PrivilegeFinding.Code;
import org.aibi.datasource.privilege.PrivilegeLevel;
import org.aibi.datasource.privilege.PrivilegeReport;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The PG account matrix of US-12 and ADR-006 §5 against the sample database: the three sample accounts,
 * plus temporary accounts for each rule of ADR-006 §1. Runs through {@link ConnectionTester}, i.e. the
 * temporary connection with session setup and {@code ReadOnlySession}, exactly like the endpoint.
 */
class PrivilegeMatrixIT {

    private static final String PW = "matrix-pw";
    /** Temporary roles of this test, dropped afterwards. */
    private static final List<String> ROLES = List.of("t33_file_reader", "t33_func_reader", "t33_maintainer",
            "t33_bypass", "t33_createdb", "t33_write_all", "t33_schema_create", "t33_db_create", "t33_column",
            "t33_sequence", "t33_owner", "t33_noinherit_su", "t33_set_writer", "t33_inherit_su", "t33_monitor",
            "t33_set_reader");
    /** Group roles without LOGIN, reached through membership. */
    private static final List<String> GROUP_ROLES = List.of("t33_writer_role", "t33_read_role");

    static ConnectionTester tester;

    @BeforeAll
    static void setUp() throws SQLException {
        tester = new ConnectionTester(new DriverDataSourceFactory(), List.of(new PostgresPrivilegeInspector()),
                new DatasourceProperties(10, List.of(), new DatasourceProperties.Pool(5, 5000, 600000)));
        List<String> sql = new ArrayList<>();
        for (String role : ROLES) {
            sql.add("CREATE ROLE " + role + " LOGIN PASSWORD '" + PW + "'");
            sql.add("GRANT USAGE ON SCHEMA sample TO " + role);
            sql.add("GRANT SELECT ON ALL TABLES IN SCHEMA sample TO " + role);
        }
        sql.addAll(List.of(
                "GRANT pg_read_server_files TO t33_file_reader",
                "GRANT EXECUTE ON FUNCTION pg_read_file(text) TO t33_func_reader",
                "GRANT MAINTAIN ON sample.regions TO t33_maintainer",
                "ALTER ROLE t33_bypass BYPASSRLS",
                "ALTER ROLE t33_createdb CREATEDB",
                "GRANT pg_write_all_data TO t33_write_all",
                "CREATE SCHEMA t33_scratch",
                "GRANT USAGE, CREATE ON SCHEMA t33_scratch TO t33_schema_create",
                "GRANT CREATE ON DATABASE sample TO t33_db_create",
                "GRANT UPDATE (manager) ON sample.regions TO t33_column",
                "CREATE SEQUENCE t33_scratch.counter",
                "GRANT USAGE ON SCHEMA t33_scratch TO t33_sequence",
                "GRANT UPDATE ON SEQUENCE t33_scratch.counter TO t33_sequence",
                "CREATE SCHEMA t33_owned AUTHORIZATION t33_owner",
                // Membership reached with SET ROLE (PR #71 review).
                "ALTER ROLE t33_noinherit_su NOINHERIT",
                "GRANT postgres TO t33_noinherit_su",
                "CREATE ROLE t33_writer_role NOLOGIN",
                "GRANT USAGE ON SCHEMA sample TO t33_writer_role",
                "GRANT INSERT ON sample.feedback TO t33_writer_role",
                "GRANT t33_writer_role TO t33_set_writer WITH INHERIT FALSE",
                "GRANT postgres TO t33_inherit_su",
                "GRANT pg_monitor TO t33_monitor",
                "CREATE ROLE t33_read_role NOLOGIN",
                "GRANT USAGE ON SCHEMA sample TO t33_read_role",
                "GRANT SELECT ON sample.regions TO t33_read_role",
                "ALTER ROLE t33_set_reader NOINHERIT",
                "GRANT t33_read_role TO t33_set_reader"));
        for (int i = 0; i < 25; i++) {
            sql.add("CREATE TABLE t33_owned.t" + String.format("%02d", i) + " (id int)");
            sql.add("ALTER TABLE t33_owned.t" + String.format("%02d", i) + " OWNER TO t33_owner");
        }
        SamplePg.asSuperuser(sql.toArray(String[]::new));
    }

    @AfterAll
    static void tearDown() throws SQLException {
        List<String> sql = new ArrayList<>(List.of(
                "DROP SCHEMA IF EXISTS t33_owned CASCADE",
                "DROP SCHEMA IF EXISTS t33_scratch CASCADE",
                "REVOKE CREATE ON DATABASE sample FROM t33_db_create",
                "REVOKE EXECUTE ON FUNCTION pg_read_file(text) FROM t33_func_reader"));
        for (String role : ROLES) {
            sql.add("DROP OWNED BY " + role);
            sql.add("DROP ROLE IF EXISTS " + role);
        }
        for (String role : GROUP_ROLES) {
            sql.add("DROP OWNED BY " + role);
            sql.add("DROP ROLE IF EXISTS " + role);
        }
        SamplePg.asSuperuser(sql.toArray(String[]::new));
    }

    // ---- membership reached with SET ROLE (PR #71 review) ---------------------------------------

    @Test
    void noInheritMemberOfASuperuserIsSuperuser() {
        PrivilegeReport report = report("t33_noinherit_su", PW);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.SUPERUSER);
        assertThat(report.findings()).containsExactly(new PrivilegeFinding(Code.ROLE_ATTRIBUTE,
                "账号可以 SET ROLE 到角色 postgres，该角色是超级用户（SUPERUSER）"));
    }

    @Test
    void nonInheritedMemberOfAWriterRoleIsWritable() {
        PrivilegeReport report = report("t33_set_writer", PW);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.WRITABLE);
        assertThat(report.findings()).containsExactly(new PrivilegeFinding(Code.TABLE_WRITE,
                "通过 SET ROLE t33_writer_role：对 sample.feedback 有 INSERT 权限"));
    }

    @Test
    void inheritingMemberOfASuperuserIsSuperuser() {
        PrivilegeReport report = report("t33_inherit_su", PW);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.SUPERUSER);
        assertThat(report.findings()).extracting(PrivilegeFinding::message)
                .containsExactly("账号可以 SET ROLE 到角色 postgres，该角色是超级用户（SUPERUSER）");
    }

    @Test
    void nonInheritedMemberOfAReadOnlyRoleStaysReadOnly() {
        PrivilegeReport report = report("t33_set_reader", PW);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.READ_ONLY);
        assertThat(report.findings()).isEmpty();
    }

    /** Side effect of WRITABLE_FUNCTIONS: pg_ls_logdir() and friends are granted to pg_monitor. */
    @Test
    void pgMonitorMemberIsWritableThroughItsDirectoryFunctions() {
        PrivilegeReport report = report("t33_monitor", PW);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.WRITABLE);
        assertThat(report.findings()).extracting(PrivilegeFinding::code).containsOnly(Code.FUNCTION_EXECUTE);
        assertThat(report.findings()).extracting(PrivilegeFinding::message).contains("账号可以执行函数 pg_ls_logdir()");
    }

    // ---- the three sample accounts (US-12 test matrix) ------------------------------------------

    @Test
    void readerIsReadOnlyWithoutFindings() {
        ConnectionTestResult result = tester.test(SamplePg.spec(SamplePg.READER, SamplePg.READER_PASSWORD));

        assertThat(result.success()).isTrue();
        assertThat(result.serverVersion()).startsWith("PostgreSQL 18.7");
        assertThat(result.privilege().level()).isEqualTo(PrivilegeLevel.READ_ONLY);
        assertThat(result.privilege().findings()).isEmpty();
    }

    @Test
    void writerIsWritableWithExactlyTheFeedbackInsert() {
        PrivilegeReport report = report(SamplePg.WRITER, SamplePg.WRITER_PASSWORD);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.WRITABLE);
        assertThat(report.findings()).containsExactly(
                new PrivilegeFinding(Code.TABLE_WRITE, "对 sample.feedback 有 INSERT 权限"));
    }

    @Test
    void superuserIsSuperuserWithOneFinding() {
        PrivilegeReport report = report(SamplePg.SUPERUSER, SamplePg.SUPERUSER_PASSWORD);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.SUPERUSER);
        assertThat(report.findings()).extracting(PrivilegeFinding::code).containsExactly(Code.ROLE_ATTRIBUTE);
    }

    // ---- temporary accounts of ADR-006 §5 -------------------------------------------------------

    @Test
    void memberOfPgReadServerFilesIsSuperuser() {
        PrivilegeReport report = report("t33_file_reader", PW);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.SUPERUSER);
        assertThat(report.findings()).contains(new PrivilegeFinding(Code.PREDEFINED_ROLE, "账号属于预定义角色 pg_read_server_files"));
    }

    @Test
    void directExecuteOnPgReadFileIsSuperuser() {
        PrivilegeReport report = report("t33_func_reader", PW);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.SUPERUSER);
        assertThat(report.findings()).containsExactly(new PrivilegeFinding(Code.FUNCTION_EXECUTE, "账号可以执行函数 pg_read_file(text)"));
    }

    @Test
    void maintainOnOneTableIsWritable() {
        PrivilegeReport report = report("t33_maintainer", PW);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.WRITABLE);
        assertThat(report.findings()).containsExactly(new PrivilegeFinding(Code.TABLE_WRITE, "对 sample.regions 有 MAINTAIN 权限"));
    }

    @Test
    void bypassRlsIsWritable() {
        PrivilegeReport report = report("t33_bypass", PW);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.WRITABLE);
        assertThat(report.findings()).extracting(PrivilegeFinding::code).containsExactly(Code.ROLE_ATTRIBUTE);
        assertThat(report.findings().getFirst().message()).contains("BYPASSRLS");
    }

    @Test
    void createDbIsWritable() {
        PrivilegeReport report = report("t33_createdb", PW);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.WRITABLE);
        assertThat(report.findings().getFirst().message()).contains("CREATEDB");
    }

    @Test
    void pgWriteAllDataIsWritable() {
        PrivilegeReport report = report("t33_write_all", PW);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.WRITABLE);
        assertThat(report.findings()).first().isEqualTo(new PrivilegeFinding(Code.PREDEFINED_ROLE, "账号属于预定义角色 pg_write_all_data"));
    }

    @Test
    void schemaCreateIsWritable() {
        PrivilegeReport report = report("t33_schema_create", PW);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.WRITABLE);
        assertThat(report.findings()).extracting(PrivilegeFinding::code).containsExactly(Code.SCHEMA_CREATE);
        assertThat(report.findings().getFirst().message()).contains("t33_scratch");
    }

    @Test
    void databaseCreateIsWritable() {
        PrivilegeReport report = report("t33_db_create", PW);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.WRITABLE);
        assertThat(report.findings()).extracting(PrivilegeFinding::code).containsExactly(Code.DATABASE_CREATE);
    }

    @Test
    void columnLevelUpdateIsWritable() {
        PrivilegeReport report = report("t33_column", PW);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.WRITABLE);
        assertThat(report.findings()).containsExactly(
                new PrivilegeFinding(Code.COLUMN_WRITE, "对 sample.regions 的部分列有 UPDATE 权限"));
    }

    @Test
    void sequenceUpdateIsWritable() {
        PrivilegeReport report = report("t33_sequence", PW);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.WRITABLE);
        assertThat(report.findings()).containsExactly(
                new PrivilegeFinding(Code.SEQUENCE_UPDATE, "对序列 t33_scratch.counter 有 UPDATE 权限（可以改序列值）"));
    }

    @Test
    void ownerOfManyTablesGetsAtMostTwentyFindings() {
        PrivilegeReport report = report("t33_owner", PW);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.WRITABLE);
        assertThat(report.findings()).hasSize(PrivilegeReport.MAX_FINDINGS);
        assertThat(report.findings().getFirst().code()).isEqualTo(Code.SCHEMA_CREATE);
        assertThat(report.findings().get(1).message())
                .isEqualTo("对 t33_owned.t00 有 INSERT、UPDATE、DELETE、TRUNCATE、REFERENCES、TRIGGER、MAINTAIN 权限");
    }

    private static PrivilegeReport report(String user, String password) {
        ConnectionTestResult result = tester.test(SamplePg.spec(user, password));
        assertThat(result.success()).as("connection test of %s: %s", user, result.failure()).isTrue();
        return result.privilege();
    }
}
