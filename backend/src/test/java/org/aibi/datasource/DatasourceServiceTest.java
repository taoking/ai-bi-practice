package org.aibi.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.aibi.TestcontainersConfig;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.reference.ReferenceRegistry;
import org.aibi.common.reference.ResourceInUseDetails;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceAccess;
import org.aibi.datasource.api.DatasourceAccessMode;
import org.aibi.datasource.connect.StoredPasswords;
import org.aibi.datasource.connect.TargetGuard;
import org.aibi.datasource.metadata.MetadataSyncService;
import org.aibi.datasource.pool.DatasourcePoolRegistry;
import org.aibi.datasource.privilege.PrivilegeLevel;
import org.aibi.datasource.privilege.PrivilegeReport;
import org.aibi.datasource.test.ConnectionTestResult;
import org.aibi.datasource.test.ConnectionTester;
import org.aibi.user.api.UserDirectory;
import org.aibi.support.Violations;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The foreign-key fallback of deleting a datasource (PRD US-72, 架构 §2.5.4 delete direction): a dataset created
 * after the reference check makes the delete hit its foreign key (ON DELETE RESTRICT). The race cannot be timed in
 * an integration test, so the repository throws what PostgreSQL would (PR #80 review).
 *
 * <p>Also that constraint violations of the audit insert are not translated like those of the business statements.
 */
class DatasourceServiceTest {

    private static final long ID = 11;
    private static final CurrentUser ADMIN = new CurrentUser(1, Role.ADMIN);
    private static final Datasource STORED = new Datasource(ID, "orders", DatabaseKind.POSTGRESQL, "db", 5432, "shop",
            "reader", "v1:x", "UTC", null, "PostgreSQL 18.7", PrivilegeLevel.READ_ONLY, PrivilegeFindings.NONE,
            Instant.EPOCH, null, null, null, DatasourceAccessMode.ALL_EDITORS, 1, 3L, Instant.EPOCH, Instant.EPOCH);

    private final DatasourceRepository repository = mock(DatasourceRepository.class);
    private final DatasourcePoolRegistry pools = mock(DatasourcePoolRegistry.class);
    private final AuditRecorder audit = mock(AuditRecorder.class);
    private final ConnectionTester tester = mock(ConnectionTester.class);
    private final MetadataSyncService metadataSync = mock(MetadataSyncService.class);
    private DatasourceService service;

    @BeforeEach
    void setUp() {
        CredentialCipher cipher = CredentialCipher.fromBase64Key(TestcontainersConfig.ENCRYPTION_KEY);
        service = new DatasourceService(repository, mock(DatasourceQueries.class), new StoredPasswords(cipher), cipher,
                mock(TargetGuard.class), tester, pools, mock(UserDirectory.class),
                new ReferenceRegistry(List.of()), new TransactionTemplate(mock(PlatformTransactionManager.class)),
                metadataSync, Clock.systemUTC(), audit, mock(DatasourceAccess.class));
        when(repository.findById(ID)).thenReturn(Optional.of(STORED));
    }

    @Test
    void foreignKeyViolationOnDeleteIsResourceInUseWithoutList() {
        DataIntegrityViolationException fk = Violations.foreignKey("fk_dataset_datasource_id");
        doThrow(fk).when(repository).deleteById(ID);

        ApiException ex = catchThrowableOfType(ApiException.class, () -> service.delete(ID, ADMIN));

        assertThat(ex.code()).isEqualTo(ErrorCode.RESOURCE_IN_USE);
        assertThat(ex.getMessage()).isEqualTo(DatasourceService.IN_USE_MESSAGE);
        assertThat(ex.details()).isSameAs(ResourceInUseDetails.UNKNOWN);
        assertThat(ex.getCause()).isSameAs(fk);
        // Nothing was deleted, so the pool stays.
        verify(pools, never()).evict(anyLong());
        verifyNoInteractions(audit);
    }

    @Test
    void otherIntegrityViolationOnDeleteIsRethrown() {
        DataIntegrityViolationException check = Violations.of("23514", "ck_something");
        doThrow(check).when(repository).deleteById(ID);

        assertThatThrownBy(() -> service.delete(ID, ADMIN)).isSameAs(check);
        verify(pools, never()).evict(anyLong());
    }

    /** A constraint violation of the audit insert must not be reported as a problem of the request (架构 §2.13.2). */
    @Test
    void foreignKeyViolationOfTheAuditInsertIsNotResourceInUse() {
        DataIntegrityViolationException fk = Violations.foreignKey("fk_dataset_datasource_id");
        doThrow(fk).when(audit).record(any());

        assertThatThrownBy(() -> service.delete(ID, ADMIN)).isSameAs(fk);
        verify(repository).deleteById(ID);
        verify(pools, never()).evict(anyLong());
    }

    @Test
    void duplicateKeyOfTheAuditInsertIsNotDuplicateNameOnCreate() {
        DuplicateKeyException duplicate = new DuplicateKeyException("audit");
        when(tester.test(any())).thenReturn(ConnectionTestResult.succeeded("PostgreSQL 18.7",
                new PrivilegeReport(PrivilegeLevel.READ_ONLY, List.of())));
        when(repository.save(any())).thenReturn(STORED);
        doThrow(duplicate).when(audit).record(any());

        assertThatThrownBy(() -> service.create(new DatasourceRequests.Create("orders", DatabaseKind.POSTGRESQL, "db",
                5432, "shop", "reader", "secret", "UTC", null, null), ADMIN)).isSameAs(duplicate);
        verifyNoInteractions(metadataSync);
    }

    @Test
    void duplicateKeyOfTheAuditInsertIsNotDuplicateNameOnUpdate() {
        DuplicateKeyException duplicate = new DuplicateKeyException("audit");
        when(repository.save(any())).thenReturn(STORED);
        doThrow(duplicate).when(audit).record(any());

        assertThatThrownBy(() -> service.update(ID, new DatasourceRequests.Update("orders", DatabaseKind.POSTGRESQL, "db",
                5432, "shop", "reader", null, "UTC", null, null, 3L), ADMIN)).isSameAs(duplicate);
        verify(repository).save(any());
    }
}
