package org.aibi;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import java.util.TreeSet;

import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaFieldAccess;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;

import org.junit.jupiter.api.Test;

/**
 * Non-vacuity check for {@code ArchitectureTest.borrowOnlyFromQueryAndMetadataSync} (架构 §2.4 rule 2, ADR-002
 * rule 6, PRD US-20): that rule passes trivially when nothing borrows, so this test proves that the production code
 * does borrow, and only where intended. Within the query module the single borrower is {@code QueryExecutor};
 * the only other allowed place is metadata sync (Sprint 3). Matched like the rule: method name and declaring class,
 * any parameters, method references included.
 */
class ConnectionBorrowersTest {

    private static final String REGISTRY = "org.aibi.datasource.pool.DatasourcePoolRegistry";
    private static final JavaClasses PRODUCTION = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("org.aibi");

    @Test
    void onlyTheQueryExecutorAndMetadataSyncBorrowConnections() {
        Set<String> borrowers = new TreeSet<>();
        for (JavaAccess<?> access : PRODUCTION.get(REGISTRY).getAccessesToSelf()) {
            String origin = access.getOriginOwner().getName();
            if (!(access instanceof JavaFieldAccess) && access.getName().equals("borrow") && !origin.equals(REGISTRY)) {
                borrowers.add(origin);
            }
        }

        assertThat(borrowers).contains("org.aibi.query.exec.QueryExecutor");
        assertThat(borrowers).allSatisfy(origin -> assertThat(origin)
                .matches("org\\.aibi\\.query\\.exec\\.QueryExecutor(\\$.*)?|org\\.aibi\\.datasource\\.metadata\\..*"));
    }
}
