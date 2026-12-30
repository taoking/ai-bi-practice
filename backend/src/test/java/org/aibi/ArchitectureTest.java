package org.aibi;

import static com.tngtech.archunit.base.DescribedPredicate.describe;
import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.assignableTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideOutsideOfPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.simpleNameEndingWith;
import static com.tngtech.archunit.core.domain.properties.HasName.Predicates.name;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaFieldAccess;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Architecture rules of 架构 §2.4 (module dependencies of §2.3 and the extra access rules).
 *
 * <p>Changing a rule requires changing 架构 §2.4 first (§5.4). Each module dependency rule must
 * select production classes. The root package is parameterized for {@link ArchitectureRulesTest}.
 */
@AnalyzeClasses(packages = ArchitectureTest.ROOT, importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    static final String ROOT = "org.aibi";

    // ---- rule 1: module dependency table (架构 §2.3) -------------------------------------------

    @ArchTest
    static final ArchRule commonDependsOnNoBusinessModule = Rules.common(ROOT);
    @ArchTest
    static final ArchRule userDependencies = Rules.user(ROOT);
    @ArchTest
    static final ArchRule authDependencies = Rules.auth(ROOT);
    @ArchTest
    static final ArchRule datasourceDependencies = Rules.datasource(ROOT);
    @ArchTest
    static final ArchRule queryDependencies = Rules.query(ROOT);
    @ArchTest
    static final ArchRule datasetDependencies = Rules.dataset(ROOT);
    @ArchTest
    static final ArchRule chartDependencies = Rules.chart(ROOT);
    @ArchTest
    static final ArchRule dashboardDependencies = Rules.dashboard(ROOT);
    @ArchTest
    static final ArchRule auditDependencies = Rules.audit(ROOT);
    @ArchTest
    static final ArchRule noModuleDependsOnAudit = Rules.auditUsers(ROOT);
    @ArchTest
    static final ArchRule reportDependencies = Rules.report(ROOT);
    @ArchTest
    static final ArchRule noModuleDependsOnReport = Rules.reportUsers(ROOT);
    @ArchTest
    static final ArchRule exportDependencies = Rules.export(ROOT);
    @ArchTest
    static final ArchRule onlyReportAndChartDependOnExport = Rules.exportUsers(ROOT);

    // ---- rule 2: connection access (ADR-002 §6) ------------------------------------------------

    @ArchTest
    static final ArchRule borrowOnlyFromQueryAndMetadataSync = Rules.borrowCallers(ROOT);
    @ArchTest
    static final ArchRule evictOnlyFromDatasourceService = Rules.evictCallers(ROOT);
    @ArchTest
    static final ArchRule poolPackageOnlyUsedByItsCallers = Rules.poolPackageUsers(ROOT);
    @ArchTest
    static final ArchRule sessionPackageOnlyUsedByQueryAndTheThreeExceptions = Rules.sessionPackageUsers(ROOT);
    @ArchTest
    static final ArchRule datasourceDoesNotDependOnQuery = Rules.datasourceNotOnQuery(ROOT);

    // ---- rules 3-5 -----------------------------------------------------------------------------

    @ArchTest
    static final ArchRule validatedSqlOnlyConstructedBySqlGuard = Rules.validatedSqlConstruction(ROOT);
    @ArchTest
    static final ArchRule sqlGenerationDoesNotSeeTheSpec = Rules.sqlNotOnSpec(ROOT);
    @ArchTest
    static final ArchRule noJpaOrHibernate = Rules.noJpa();

    // ---- rule 6: one role annotation per endpoint (架构 §2.5.3) ----------------------------------

    @ArchTest
    static final ArchRule everyEndpointHasExactlyOneRoleAnnotation = Rules.oneRoleAnnotation(ROOT);
    @ArchTest
    static final ArchRule publicEndpointOnlyInAuth = Rules.publicEndpointOnlyInAuth(ROOT);

    // ---- rules 7-10 ----------------------------------------------------------------------------

    @ArchTest
    static final ArchRule controllersOnlyCallServices = Rules.controllersOnlyCallServices(ROOT);
    @ArchTest
    static final ArchRule rawJdbcAndHikariOnlyInDatasourceAndQuery = Rules.rawJdbcOnlyInDatasourceAndQuery(ROOT);
    @ArchTest
    static final ArchRule reportsExecuteNoCode = Rules.reportExecutesNoCode(ROOT);
    @ArchTest
    static final ArchRule apachePoiOnlyInExport = Rules.poiOnlyInExport(ROOT);

    /** Rule definitions, parameterized by the root package. */
    static final class Rules {

        static final List<String> ROLE_ANNOTATIONS = List.of("AdminOnly", "EditorOrAdmin", "AnyRole", "PublicEndpoint");
        static final String ERROR_CONTROLLER = "org.springframework.boot.webmvc.error.ErrorController";

        private Rules() {
        }

        static ArchRule common(String root) {
            return classes().that().resideInAPackage(root + ".common..")
                    .should().onlyDependOnClassesThat(resideOutsideOfPackage(root + "..")
                            .or(resideInAPackage(root + ".common..")))
                    .allowEmptyShould(false)
                    .because("common is the shared kernel and depends on no business module (架构 §2.3)");
        }

        static ArchRule user(String root) {
            return module(root, "user");
        }

        static ArchRule auth(String root) {
            return module(root, "auth", "user.api..");
        }

        static ArchRule datasource(String root) {
            return module(root, "datasource", "user.api..");
        }

        static ArchRule query(String root) {
            return module(root, "query", "datasource.api..", "datasource.pool..", "datasource.session..");
        }

        static ArchRule dataset(String root) {
            return module(root, "dataset", queryPublicPart(root), "user.api..", "datasource.api..");
        }

        static ArchRule chart(String root) {
            return module(root, "chart", queryPublicPart(root), "user.api..", "dataset.api..", "export..");
        }

        static ArchRule dashboard(String root) {
            return module(root, "dashboard", queryPublicPart(root), "user.api..", "dataset.api..", "chart.api..");
        }

        static ArchRule audit(String root) {
            return module(root, "audit", "user.api..");
        }

        /** Also covers classes outside the module table, e.g. in the root package. */
        static ArchRule auditUsers(String root) {
            return noClasses().that().resideOutsideOfPackage(root + ".audit..")
                    .should().dependOnClassesThat().resideInAPackage(root + ".audit..")
                    .because("modules write the audit log through common.audit.AuditRecorder (架构 §2.3, §2.13)");
        }

        static ArchRule report(String root) {
            return module(root, "report", queryPublicPart(root), "user.api..", "dataset.api..", "export..");
        }

        /** Also covers classes outside the module table, e.g. in the root package. */
        static ArchRule reportUsers(String root) {
            return noClasses().that().resideOutsideOfPackage(root + ".report..")
                    .should().dependOnClassesThat().resideInAPackage(root + ".report..")
                    .because("modules learn what a report uses through common.reference (架构 §2.3)");
        }

        static ArchRule export(String root) {
            return module(root, "export");
        }

        /** Also covers classes outside the module table, e.g. in the root package. */
        static ArchRule exportUsers(String root) {
            return noClasses().that().resideOutsideOfPackages(root + ".export..", root + ".report..",
                            root + ".chart..")
                    .should().dependOnClassesThat().resideInAPackage(root + ".export..")
                    .because("only report and chart may depend on export; dashboard exports through chart.api "
                            + "(架构 §2.3, §2.16, §2.17)");
        }

        /*
         * Rule 2 matches borrow / evict by method name and declaring class with any parameters, and covers
         * method references too, so changing the signature cannot make the rule pass vacuously (PR #53 review).
         */

        static ArchRule borrowCallers(String root) {
            return noClasses().that().resideOutsideOfPackages(
                            root + ".query..", root + ".datasource.metadata..", root + ".datasource.pool..")
                    .should().accessTargetWhere(poolRegistryMethod(root, "borrow"))
                    .because("only the query module and metadata sync borrow datasource connections (ADR-002 §6)");
        }

        static ArchRule evictCallers(String root) {
            return noClasses().that().doNotHaveFullyQualifiedName(root + ".datasource.DatasourceService")
                    .and().resideOutsideOfPackage(root + ".datasource.pool..")
                    .should().accessTargetWhere(poolRegistryMethod(root, "evict"))
                    .because("pools are evicted only after a datasource changes (架构 §2.7.1)");
        }

        static ArchRule poolPackageUsers(String root) {
            return noClasses().that().resideOutsideOfPackages(
                            root + ".datasource.pool..", root + ".query..", root + ".datasource.metadata..")
                    .and().doNotHaveFullyQualifiedName(root + ".datasource.DatasourceService")
                    .should().dependOnClassesThat().resideInAPackage(root + ".datasource.pool..")
                    .because("only borrow and evict callers may touch datasource.pool (架构 §2.4 rule 2)");
        }

        static ArchRule sessionPackageUsers(String root) {
            return noClasses().that().resideOutsideOfPackages(
                            root + ".datasource.session..", root + ".query..", root + ".datasource.test..",
                            root + ".datasource.privilege..", root + ".datasource.metadata..")
                    .should().dependOnClassesThat().resideInAPackage(root + ".datasource.session..")
                    .because("ReadOnlySession is for queries plus connection test, privilege check and sync (ADR-002 §6)");
        }

        static ArchRule datasourceNotOnQuery(String root) {
            return noClasses().that().resideInAPackage(root + ".datasource..")
                    .should().dependOnClassesThat().resideInAPackage(root + ".query..")
                    .allowEmptyShould(true)
                    .because("query reuses datasource's session handling, never the other way round (架构 §2.4)");
        }

        static ArchRule validatedSqlConstruction(String root) {
            String validatedSql = root + ".query.sqlguard.ValidatedSql";
            DescribedPredicate<JavaAccess<?>> constructsValidatedSql = describe(
                    "constructor of " + validatedSql,
                    access -> access.getName().equals("<init>") && access.getTargetOwner().getFullName().equals(validatedSql));
            return noClasses().that().resideOutsideOfPackage(root + ".query.sqlguard..")
                    .should().accessTargetWhere(constructsValidatedSql)
                    .because("only SqlGuard may vouch that SQL is a single read-only SELECT (ADR-003 rule 3)");
        }

        static ArchRule sqlNotOnSpec(String root) {
            return noClasses().that().resideInAPackage(root + ".query.sql..")
                    .should().dependOnClassesThat().resideInAPackage(root + ".query.spec..")
                    .allowEmptyShould(true)
                    .because("SQL generation only sees the IR and AST, never the chart spec (架构 §2.4)");
        }

        static ArchRule noJpa() {
            return noClasses().should().dependOnClassesThat().resideInAnyPackage("jakarta.persistence..", "org.hibernate..")
                    .because("persistence is Spring Data JDBC / JdbcClient only (ADR-005 rule 1)");
        }

        static ArchRule oneRoleAnnotation(String root) {
            List<String> annotations = ROLE_ANNOTATIONS.stream().map(a -> root + ".common.security." + a).toList();
            return methods().that().areMetaAnnotatedWith(RequestMapping.class)
                    .and().areDeclaredInClassesThat(resideInAPackage(root + "..").and(not(assignableTo(ERROR_CONTROLLER))))
                    .should(haveExactlyOneOf(annotations))
                    .allowEmptyShould(true)
                    .because("every endpoint states its roles explicitly (架构 §2.5.3); the error controller is not an endpoint");
        }

        static ArchRule publicEndpointOnlyInAuth(String root) {
            return methods().that().areAnnotatedWith(root + ".common.security.PublicEndpoint")
                    .should().beDeclaredInClassesThat().resideInAPackage(root + ".auth..")
                    .allowEmptyShould(true)
                    .because("public endpoints are limited to health, csrf and login (架构 §2.5.3)");
        }

        static ArchRule controllersOnlyCallServices(String root) {
            DescribedPredicate<JavaClass> dataAccess = resideInAPackage(root + "..")
                    .and(simpleNameEndingWith("Repository").or(simpleNameEndingWith("Queries")))
                    .or(name("org.springframework.jdbc.core.simple.JdbcClient"))
                    .as("repositories, *Queries or JdbcClient");
            return noClasses().that().areAnnotatedWith(RestController.class).or().areAnnotatedWith(Controller.class)
                    .should().dependOnClassesThat(dataAccess)
                    .because("controllers only call services (架构 §2.4 rule 7)");
        }

        static ArchRule rawJdbcOnlyInDatasourceAndQuery(String root) {
            return noClasses().that().resideOutsideOfPackages(root + ".datasource..", root + ".query..")
                    .should().dependOnClassesThat().haveFullyQualifiedName("java.sql.DriverManager")
                    .orShould().dependOnClassesThat().resideInAPackage("com.zaxxer.hikari..")
                    .because("the metadata pool is Boot's; only datasource and query build connections (架构 §2.4 rule 8)");
        }

        static ArchRule reportExecutesNoCode(String root) {
            return noClasses().that().resideInAPackage(root + ".report..")
                    .should().dependOnClassesThat().resideInAnyPackage("javax.script..",
                            "org.springframework.expression..", "freemarker..", "org.apache.velocity..",
                            "org.thymeleaf..", "com.github.mustachejava..", "com.samskivert.mustache..")
                    .allowEmptyShould(false)
                    .because("formulas are evaluated by our own parser, never as code (架构 §2.4 rule 9, ADR-008)");
        }

        static ArchRule poiOnlyInExport(String root) {
            return noClasses().that().resideOutsideOfPackage(root + ".export..")
                    .should().dependOnClassesThat().resideInAnyPackage("org.apache.poi..", "org.apache.commons.compress..")
                    .because("Apache POI, with the zip library it brings, is isolated inside the export module (架构 §2.4 rule 10, ADR-009)");
        }

        /**
         * Classes of {@code module} may depend on their own module, common, the listed packages
         * (relative to root, e.g. {@code user.api..}) and anything outside the root package.
         */
        private static ArchRule module(String root, String module, String... allowed) {
            return module(root, module, null, allowed);
        }

        private static ArchRule module(String root, String module, DescribedPredicate<JavaClass> extra,
                String... allowed) {
            List<String> packages = new ArrayList<>(List.of(root + "." + module + "..", root + ".common.."));
            Arrays.stream(allowed).map(p -> root + "." + p).forEach(packages::add);
            DescribedPredicate<JavaClass> target = resideOutsideOfPackage(root + "..")
                    .or(resideInAnyPackage(packages.toArray(String[]::new)));
            String description = "common, " + module + ", " + String.join(", ", allowed);
            if (extra != null) {
                target = target.or(extra);
                description += ", " + extra.getDescription();
            }
            return classes().that().resideInAPackage(root + "." + module + "..")
                    .should().onlyDependOnClassesThat(target.as(description + " or non-" + root + " classes"))
                    .allowEmptyShould(false)
                    .because("module dependencies follow 架构 §2.3");
        }

        /** {@code QueryService} plus the request, result, spec and spi packages (架构 §2.2). */
        private static DescribedPredicate<JavaClass> queryPublicPart(String root) {
            DescribedPredicate<JavaClass> queryService = describe("QueryService",
                    javaClass -> javaClass.getFullName().equals(root + ".query.QueryService"));
            return queryService.or(resideInAnyPackage(root + ".query.request..", root + ".query.result..",
                    root + ".query.spec..", root + ".query.spi..")).as("public part of query");
        }

        /** Calls of and method references to {@code DatasourcePoolRegistry.<name>}, whatever the parameters. */
        private static DescribedPredicate<JavaAccess<?>> poolRegistryMethod(String root, String name) {
            String owner = root + ".datasource.pool.DatasourcePoolRegistry";
            return describe(owner + "." + name + "(..) with any parameters",
                    access -> !(access instanceof JavaFieldAccess) && access.getName().equals(name)
                            && access.getTargetOwner().getFullName().equals(owner));
        }

        private static ArchCondition<JavaMethod> haveExactlyOneOf(List<String> annotations) {
            return new ArchCondition<>("be annotated with exactly one of " + annotations) {
                @Override
                public void check(JavaMethod method, ConditionEvents events) {
                    List<String> present = annotations.stream().filter(method::isAnnotatedWith).toList();
                    if (present.size() != 1) {
                        events.add(SimpleConditionEvent.violated(method,
                                method.getFullName() + " has role annotations " + present));
                    }
                }
            };
        }
    }
}
