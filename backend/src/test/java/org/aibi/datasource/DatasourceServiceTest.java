package org.aibi.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.time.Clock;
import java.util.List;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.reference.ReferenceRegistry;
import org.aibi.common.reference.ResourceInUseDetails;
import org.aibi.datasource.connect.StoredPasswords;
import org.aibi.datasource.connect.TargetGuard;
import org.aibi.datasource.metadata.MetadataSyncService;
import org.aibi.datasource.pool.DatasourcePoolRegistry;
import org.aibi.datasource.test.ConnectionTester;
import org.aibi.user.api.UserDirectory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The foreign-key fallback of deleting a datasource (PRD US-72, 架构 §2.5.4 delete direction): a dataset created
 * after the reference check makes the delete hit its foreign key (ON DELETE RESTRICT). The race cannot be timed in
 * an integration test, so the repository throws what PostgreSQL would (PR #80 review).
 */
class DatasourceServiceTest {

    private static final long ID = 11;

    private final DatasourceRepository repository = mock(DatasourceRepository.class);
    private final DatasourcePoolRegistry pools = mock(DatasourcePoolRegistry.class);
    private DatasourceService service;

    @BeforeEach
    void setUp() {
        CredentialCipher cipher = CredentialCipher.fromBase64Key(TestcontainersConfig.ENCRYPTION_KEY);
        service = new DatasourceService(repository, mock(DatasourceQueries.class), new StoredPasswords(cipher), cipher,
                mock(TargetGuard.class), mock(ConnectionTester.class), pools, mock(UserDirectory.class),
                new ReferenceRegistry(List.of()), new TransactionTemplate(mock(PlatformTransactionManager.class)),
                mock(MetadataSyncService.class), Clock.systemUTC());
        when(repository.existsById(ID)).thenReturn(true);
    }

    @Test
    void foreignKeyViolationOnDeleteIsResourceInUseWithoutList() {
        DataIntegrityViolationException fk = violation("23503");
        doThrow(fk).when(repository).deleteById(ID);

        ApiException ex = catchThrowableOfType(ApiException.class, () -> service.delete(ID));

        assertThat(ex.code()).isEqualTo(ErrorCode.RESOURCE_IN_USE);
        assertThat(ex.getMessage()).isEqualTo(DatasourceService.IN_USE_MESSAGE);
        assertThat(ex.details()).isSameAs(ResourceInUseDetails.UNKNOWN);
        assertThat(ex.getCause()).isSameAs(fk);
        // Nothing was deleted, so the pool stays.
        verify(pools, never()).evict(anyLong());
    }

    @Test
    void otherIntegrityViolationOnDeleteIsRethrown() {
        DataIntegrityViolationException check = violation("23514");
        doThrow(check).when(repository).deleteById(ID);

        assertThatThrownBy(() -> service.delete(ID)).isSameAs(check);
        verify(pools, never()).evict(anyLong());
    }

    /** As Spring translates it: the driver's SQLException with its SQLState is the cause. */
    private static DataIntegrityViolationException violation(String sqlState) {
        return new DataIntegrityViolationException("violation", new SQLException("violation", sqlState));
    }
}
