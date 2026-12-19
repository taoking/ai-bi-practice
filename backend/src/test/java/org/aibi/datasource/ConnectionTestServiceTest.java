package org.aibi.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.crypto.CredentialDecryptException;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.datasource.api.ConnectionFailureReason;
import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.datasource.connect.ConnectionSpecLookup;
import org.aibi.datasource.connect.StoredPasswords;
import org.aibi.datasource.connect.StoredTarget;
import org.aibi.datasource.connect.TargetGuard;
import org.aibi.datasource.privilege.PrivilegeLevel;
import org.aibi.datasource.privilege.PrivilegeReport;
import org.aibi.datasource.test.ConnectionTestResult;
import org.aibi.datasource.test.ConnectionTester;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

/**
 * Defaults and branches of the connection test before anything connects (US-10, US-11), and the stored-password
 * rule of 架构 §2.7.6 (#73): a changed target with an empty password is refused before decrypting or connecting.
 */
class ConnectionTestServiceTest {

    private static final long STORED_ID = 7;
    /** Stored on a non-default port, so leaving the port out of the request changes the target. */
    private static final int STORED_PORT = 6543;
    private static final long MYSQL_ID = 8;
    private static final CredentialCipher REAL = CredentialCipher.fromBase64Key("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=");

    CredentialCipher cipher = spy(REAL);
    StoredTarget stored = new StoredTarget(STORED_ID, DatabaseKind.POSTGRESQL,
            new ConnectionIdentity("db", STORED_PORT, "sample", "bi_reader"), REAL.encrypt("stored-pw"), ZoneId.of("UTC"));
    StoredTarget storedMysql = new StoredTarget(MYSQL_ID, DatabaseKind.MYSQL,
            new ConnectionIdentity("db", STORED_PORT, "sample", "bi_reader"), REAL.encrypt("stored-pw"), ZoneId.of("UTC"));
    ConnectionSpecLookup lookup = id -> id == STORED_ID ? Optional.of(stored)
            : id == MYSQL_ID ? Optional.of(storedMysql) : Optional.empty();
    TargetGuard targetGuard = mock(TargetGuard.class);
    ConnectionTester tester = mock(ConnectionTester.class);
    ConnectionTestService service = new ConnectionTestService(lookup, new StoredPasswords(cipher), targetGuard, tester);

    @BeforeEach
    void tester() {
        when(tester.test(any(), anyLong())).thenReturn(ConnectionTestResult.succeeded("PostgreSQL 18.7",
                new PrivilegeReport(PrivilegeLevel.READ_ONLY, List.of())));
    }

    @Test
    void portDefaultsTo5432AndTimezoneToUtc() {
        service.test(request("db.example", null, "sample", "bi_reader", "pw", null, null));

        ConnectionSpec spec = tested();
        assertThat(spec.port()).isEqualTo(5432);
        assertThat(spec.timezone()).isEqualTo(ZoneId.of("UTC"));
    }

    /** US-15: MySQL is accepted from Sprint 2, with 3306 as the default port (US-10). */
    @Test
    void mysqlPortDefaultsTo3306() {
        service.test(new ConnectionTestRequest(null, DatabaseKind.MYSQL, "db.example", null, "sample", "bi_reader", "pw",
                "Asia/Shanghai"));

        ConnectionSpec spec = tested();
        assertThat(spec.kind()).isEqualTo(DatabaseKind.MYSQL);
        assertThat(spec.port()).isEqualTo(3306);
        assertThat(spec.timezone()).isEqualTo(ZoneId.of("Asia/Shanghai"));
    }

    @Test
    void givenPortAndTimezoneAreUsed() {
        service.test(request("db.example", 6543, "sample", "bi_reader", "pw", "Asia/Shanghai", null));

        ConnectionSpec spec = tested();
        assertThat(spec.port()).isEqualTo(6543);
        assertThat(spec.timezone()).isEqualTo(ZoneId.of("Asia/Shanghai"));
        assertThat(spec.password()).isEqualTo("pw");
    }

    @Test
    void resolutionFailureStopsBeforeDriverConnection() {
        when(targetGuard.failure(any(ConnectionIdentity.class))).thenReturn(Optional.of(ConnectionFailureReason.HOST_UNREACHABLE));

        ConnectionTestResult result = service.test(request("db.example", null, "sample", "bi_reader", "pw", null, null));

        assertThat(result.failure().reason()).isEqualTo(ConnectionFailureReason.HOST_UNREACHABLE);
        verify(tester, never()).test(any(), anyLong());
    }

    @Test
    void theMetadataDatabaseIsRefusedWithoutConnecting() {
        when(targetGuard.failure(any(ConnectionIdentity.class))).thenReturn(Optional.of(ConnectionFailureReason.TARGET_FORBIDDEN));

        ConnectionTestResult result = service.test(request("db.example", null, "sample", "bi_reader", "pw", null, null));

        assertThat(result.success()).isFalse();
        assertThat(result.failure().reason()).isEqualTo(ConnectionFailureReason.TARGET_FORBIDDEN);
        verify(tester, never()).test(any(), anyLong());
    }

    // ---- the stored password (架构 §2.7.6) ------------------------------------------------------

    @Test
    void emptyPasswordForTheUnchangedTargetUsesTheStoredOne() {
        service.test(request("db", STORED_PORT, "sample", "bi_reader", "", null, STORED_ID));

        assertThat(tested().password()).isEqualTo("stored-pw");
    }

    @Test
    void nullPasswordCountsAsEmpty() {
        service.test(request("db", STORED_PORT, "sample", "bi_reader", null, null, STORED_ID));

        assertThat(tested().password()).isEqualTo("stored-pw");
    }

    @Test
    void aGivenPasswordWinsAndNothingIsDecryptedOrCompared() {
        service.test(request("elsewhere", 1234, "other", "someone", "new-pw", null, STORED_ID));

        assertThat(tested().password()).isEqualTo("new-pw");
        verify(cipher, never()).decrypt(anyString());
    }

    /** 架构 §2.7.6 必测: each part of the target on its own, the type, a left-out port, and case. */
    static Stream<Arguments> changedTargets() {
        return Stream.of(
                Arguments.of("host", request("other", STORED_PORT, "sample", "bi_reader", "", null, STORED_ID)),
                Arguments.of("host case", request("DB", STORED_PORT, "sample", "bi_reader", "", null, STORED_ID)),
                Arguments.of("port", request("db", 5433, "sample", "bi_reader", "", null, STORED_ID)),
                Arguments.of("port left out (default 5432)", request("db", null, "sample", "bi_reader", "", null, STORED_ID)),
                Arguments.of("database", request("db", STORED_PORT, "other", "bi_reader", "", null, STORED_ID)),
                Arguments.of("username", request("db", STORED_PORT, "sample", "bi_writer", null, null, STORED_ID)),
                Arguments.of("type", request("db", STORED_PORT, "sample", "bi_reader", "", null, MYSQL_ID)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("changedTargets")
    void aChangedTargetWithAnEmptyPasswordIsRefusedBeforeDecryptingOrConnecting(String change, ConnectionTestRequest request) {
        assertThatThrownBy(() -> service.test(request)).isInstanceOfSatisfying(ValidationFailedException.class, e -> {
            assertThat(e.fieldErrors()).singleElement().satisfies(error -> {
                assertThat(error.field()).isEqualTo("password");
                assertThat(error.code()).isEqualTo(FieldErrorItem.REENTRY_REQUIRED);
                assertThat(error.message()).contains("类型").contains("主机").contains("请重新输入密码");
            });
        });
        verify(cipher, never()).decrypt(anyString());
        verify(tester, never()).test(any(), anyLong());
        verify(targetGuard, never()).failure(any(ConnectionIdentity.class));
    }

    @Test
    void changingBackToTheStoredTargetNeedsNoPassword() {
        assertThatThrownBy(() -> service.test(request("other", STORED_PORT, "sample", "bi_reader", "", null, STORED_ID)))
                .isInstanceOf(ValidationFailedException.class);

        service.test(request("db", STORED_PORT, "sample", "bi_reader", "", null, STORED_ID));

        assertThat(tested().password()).isEqualTo("stored-pw");
    }

    @Test
    void resolutionTimeoutDoesNotDecryptOrConnect() {
        when(targetGuard.failure(any(ConnectionIdentity.class))).thenReturn(Optional.of(ConnectionFailureReason.TIMEOUT));
        when(tester.timeoutMessage()).thenReturn("连接超时");

        var result = service.test(request("db", STORED_PORT, "sample", "bi_reader", "", null, STORED_ID));

        assertThat(result.failure().reason()).isEqualTo(ConnectionFailureReason.TIMEOUT);
        verify(cipher, never()).decrypt(anyString());
        verify(tester, never()).test(any(), anyLong());
    }

    @Test
    void theMetadataDatabaseGuardRunsBeforeDecrypting() {
        when(targetGuard.failure(any(ConnectionIdentity.class))).thenReturn(Optional.of(ConnectionFailureReason.TARGET_FORBIDDEN));

        ConnectionTestResult result = service.test(request("db", STORED_PORT, "sample", "bi_reader", "", null, STORED_ID));

        assertThat(result.failure().reason()).isEqualTo(ConnectionFailureReason.TARGET_FORBIDDEN);
        verify(cipher, never()).decrypt(anyString());
    }

    @Test
    void aStoredPasswordThatCannotBeDecryptedIsReportedAndNotTried() {
        stored = new StoredTarget(STORED_ID, DatabaseKind.POSTGRESQL, stored.identity(),
                CredentialCipher.fromBase64Key("ZmVkY2JhOTg3NjU0MzIxMGZlZGNiYTk4NzY1NDMyMTA=").encrypt("x"), ZoneId.of("UTC"));

        assertThatThrownBy(() -> service.test(request("db", STORED_PORT, "sample", "bi_reader", "", null, STORED_ID)))
                .isInstanceOf(CredentialDecryptException.class);
        verify(tester, never()).test(any(), anyLong());
    }

    @Test
    void unknownDatasourceIdIsNotFoundEvenWithAPassword() {
        assertThatThrownBy(() -> service.test(request("db", null, "sample", "bi_reader", "pw", null, 99L)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND));
        verify(tester, never()).test(any(), anyLong());
    }

    @Test
    void codeLevelValidation() {
        assertFieldErrors(request("db.example", null, "sample", "bi_reader", null, null, null), "password");
        assertFieldErrors(request("db.example", null, "sample", "bi_reader", "", null, null), "password");
        assertFieldErrors(request("db.example", null, "sample", "bi_reader", "pw", "Mars/Olympus", null), "timezone");
        verify(tester, never()).test(any(), anyLong());
    }

    private static ConnectionTestRequest request(String host, Integer port, String database, String username,
            String password, String timezone, Long datasourceId) {
        return new ConnectionTestRequest(datasourceId, DatabaseKind.POSTGRESQL, host, port, database, username,
                password, timezone);
    }

    private ConnectionSpec tested() {
        ArgumentCaptor<ConnectionSpec> spec = ArgumentCaptor.forClass(ConnectionSpec.class);
        verify(tester).test(spec.capture(), anyLong());
        return spec.getValue();
    }

    private void assertFieldErrors(ConnectionTestRequest request, String field) {
        assertThatThrownBy(() -> service.test(request)).isInstanceOfSatisfying(ValidationFailedException.class,
                e -> assertThat(e.fieldErrors()).extracting(FieldErrorItem::field).containsExactly(field));
    }
}
