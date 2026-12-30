package org.aibi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;

import org.aibi.ArchitectureTest.Rules;
import org.junit.jupiter.api.Test;

/**
 * Checks the architecture rules against {@code archfixture}, a miniature of the package layout
 * with known violations. Each rule must report exactly the expected violators.
 */
class ArchitectureRulesTest {

    private static final String ROOT = "archfixture";
    private static final JavaClasses FIXTURES = new ClassFileImporter().importPackages(ROOT);
    private static final List<String> FIXTURE_CLASSES = FIXTURES.stream().map(JavaClass::getName)
            .sorted(Comparator.comparingInt(String::length).reversed()).toList();
    private static final Pattern ORIGIN = Pattern.compile(ROOT + "\\.[\\w.$]+");

    @Test
    void moduleDependencyTable() {
        assertViolators(Rules.common(ROOT), "common.BadCommon");
        assertViolators(Rules.user(ROOT), "user.BadAuditCaller", "user.BadReportCaller", "user.BadExportCaller");
        assertViolators(Rules.auth(ROOT), "auth.BadAuth");
        assertViolators(Rules.datasource(ROOT), "datasource.QueryCaller");
        assertViolators(Rules.query(ROOT));
        assertViolators(Rules.dataset(ROOT), "dataset.BadBorrower");
        assertViolators(Rules.chart(ROOT), "chart.BadChartQueryUser");
        assertViolators(Rules.audit(ROOT), "audit.BadAudit");
        assertViolators(Rules.report(ROOT), "report.BadReport");
        assertViolators(Rules.export(ROOT), "export.BadExport");
        assertViolators(Rules.dashboard(ROOT), "dashboard.BadExportCaller");
    }

    @Test
    void noModuleDependsOnAudit() {
        // user.GoodAuditCaller uses common.audit, which must not be mistaken for the audit module.
        assertViolators(Rules.auditUsers(ROOT), "user.BadAuditCaller", "RootAuditCaller");
    }

    @Test
    void noModuleDependsOnReport() {
        assertViolators(Rules.reportUsers(ROOT), "user.BadReportCaller", "RootReportCaller");
    }

    @Test
    void onlyReportAndChartDependOnExport() {
        // chart.GoodExportCaller is allowed; a dashboard has to go through chart.api.
        assertViolators(Rules.exportUsers(ROOT), "user.BadExportCaller", "dashboard.BadExportCaller", "RootExportCaller");
    }

    @Test
    void missingModuleFailsDependencyCheck() {
        assertThatThrownBy(() -> Rules.dashboard(ROOT + ".missing").check(FIXTURES))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("archfixture.missing.dashboard..")
                .hasMessageContaining("failed to check any classes");
    }

    @Test
    void connectionAccess() {
        // Overloads with other signatures and method references count too (PR #53 review).
        assertViolators(Rules.borrowCallers(ROOT), "dataset.BadBorrower",
                "datasource.test.SignatureChangedBorrower", "datasource.test.BorrowByReference");
        assertViolators(Rules.evictCallers(ROOT), "datasource.BadEvictor",
                "datasource.SignatureChangedEvictor", "datasource.EvictByReference");
        assertViolators(Rules.poolPackageUsers(ROOT), "dataset.BadBorrower", "datasource.BadEvictor",
                "datasource.test.SignatureChangedBorrower", "datasource.test.BorrowByReference",
                "datasource.SignatureChangedEvictor", "datasource.EvictByReference");
        assertViolators(Rules.sessionPackageUsers(ROOT), "dataset.BadBorrower");
        assertViolators(Rules.datasourceNotOnQuery(ROOT), "datasource.QueryCaller");
    }

    @Test
    void validatedSqlConstructionIncludingConstructorReferences() {
        assertViolators(Rules.validatedSqlConstruction(ROOT), "query.plan.SqlSmuggler", "query.plan.SqlSmugglerByReference");
    }

    @Test
    void sqlGenerationDoesNotSeeTheSpec() {
        assertViolators(Rules.sqlNotOnSpec(ROOT), "query.sql.BadRenderer");
    }

    @Test
    void noJpaOrHibernate() {
        assertViolators(Rules.noJpa(), "user.HibernateUser");
    }

    @Test
    void roleAnnotations() {
        List<String> details = Rules.oneRoleAnnotation(ROOT).evaluate(FIXTURES).getFailureReport().getDetails();
        assertThat(String.join("\n", details)).contains("RoleController.noRole()", "RoleController.twoRoles()")
                .doesNotContain("adminOnly()", "publicLogin()", "helper()", "FixtureErrorController", "ChartController");

        assertViolators(Rules.publicEndpointOnlyInAuth(ROOT), "chart.PublicChartController");
    }

    @Test
    void controllersOnlyCallServices() {
        assertViolators(Rules.controllersOnlyCallServices(ROOT), "chart.ChartController");
    }

    @Test
    void rawJdbcOnlyInDatasourceAndQuery() {
        assertViolators(Rules.rawJdbcOnlyInDatasourceAndQuery(ROOT), "user.DriverUser");
    }

    @Test
    void reportExecutesNoCode() {
        assertViolators(Rules.reportExecutesNoCode(ROOT), "report.ScriptFormula", "report.SpelFormula");
    }

    @Test
    void apachePoiOnlyInExport() {
        // export.GoodExport uses POI and is allowed; the classes outside export must fail.
        assertViolators(Rules.poiOnlyInExport(ROOT), "report.DirectPoiWriter", "report.DirectZipReader");
    }

    /** The rule must report exactly the given fixture classes (relative to the fixture root), no more. */
    private static void assertViolators(ArchRule rule, String... expected) {
        List<String> details = rule.evaluate(FIXTURES).getFailureReport().getDetails();
        Set<String> actual = new TreeSet<>();
        for (String line : details) {
            actual.add(originClass(line));
        }
        Set<String> wanted = new TreeSet<>();
        for (String name : expected) {
            wanted.add(ROOT + "." + name);
        }
        assertThat(actual).as(rule.getDescription() + "\n" + String.join("\n", details)).isEqualTo(wanted);
    }

    /** The class a violation line starts from: the fixture class whose name prefixes the first fixture token. */
    private static String originClass(String line) {
        Matcher token = ORIGIN.matcher(line);
        if (!token.find()) {
            return line;
        }
        String origin = token.group();
        return FIXTURE_CLASSES.stream()
                .filter(name -> origin.equals(name) || origin.startsWith(name + ".") || origin.startsWith(name + "$"))
                .findFirst().orElse(origin);
    }
}
