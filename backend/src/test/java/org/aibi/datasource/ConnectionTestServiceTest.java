package org.aibi.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.datasource.api.ConnectionFailureReason;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.datasource.connect.ConnectionSpecLookup;
import org.aibi.datasource.connect.TargetGuard;
import org.aibi.datasource.privilege.PrivilegeLevel;
import org.aibi.datasource.privilege.PrivilegeReport;
import org.aibi.datasource.test.ConnectionTestResult;
import org.aibi.datasource.test.ConnectionTester;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Defaults and branches of the connection test before anything connects (US-10, US-11). */
class ConnectionTestServiceTest {

    private static final long STORED_ID = 7;
    private static final ConnectionSpec STORED = new ConnectionSpec(DatabaseKind.POSTGRESQL, "stored", 5432, "sample",
            "bi_reader", "stored-pw", ZoneId.of("UTC"));

    ConnectionSpecLookup lookup = id -> id == STORED_ID ? Optional.of(STORED) : Optional.empty();
    TargetGuard targetGuard = mock(TargetGuard.class);
    ConnectionTester tester = mock(ConnectionTester.class);
    ConnectionTestService service = new ConnectionTestService(lookup, targetGuard, tester);

    @BeforeEach
    void tester() {
        when(tester.test(any())).thenReturn(ConnectionTestResult.succeeded("PostgreSQL 18.7",
                new PrivilegeReport(PrivilegeLevel.READ_ONLY, List.of())));
    }

    @Test
    void portDefaultsTo5432AndTimezoneToUtc() {
        service.test(request(null, null, "pw", null));

        ConnectionSpec spec = tested();
        assertThat(spec.port()).isEqualTo(5432);
        assertThat(spec.timezone()).isEqualTo(ZoneId.of("UTC"));
    }

    @Test
    void givenPortAndTimezoneAreUsed() {
        service.test(request(6543, "Asia/Shanghai", "pw", null));

        ConnectionSpec spec = tested();
        assertThat(spec.port()).isEqualTo(6543);
        assertThat(spec.timezone()).isEqualTo(ZoneId.of("Asia/Shanghai"));
        assertThat(spec.password()).isEqualTo("pw");
    }

    @Test
    void theMetadataDatabaseIsRefusedWithoutConnecting() {
        when(targetGuard.forbids(any())).thenReturn(true);

        ConnectionTestResult result = service.test(request(null, null, "pw", null));

        assertThat(result.success()).isFalse();
        assertThat(result.failure().reason()).isEqualTo(ConnectionFailureReason.TARGET_FORBIDDEN);
        verify(tester, never()).test(any());
    }

    @Test
    void emptyPasswordWithADatasourceIdUsesTheStoredOne() {
        service.test(request(null, null, "", STORED_ID));

        assertThat(tested().password()).isEqualTo("stored-pw");
    }

    @Test
    void aGivenPasswordWinsOverTheStoredOne() {
        service.test(request(null, null, "new-pw", STORED_ID));

        assertThat(tested().password()).isEqualTo("new-pw");
    }

    @Test
    void unknownDatasourceIdIsNotFoundEvenWithAPassword() {
        assertThatThrownBy(() -> service.test(request(null, null, "pw", 99L)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND));
        verify(tester, never()).test(any());
    }

    @Test
    void codeLevelValidation() {
        assertFieldErrors(new ConnectionTestRequest(null, DatabaseKind.MYSQL, "db", null, "sample", "u", "pw", null), "type");
        assertFieldErrors(request(null, null, null, null), "password");
        assertFieldErrors(request(null, null, "", null), "password");
        assertFieldErrors(request(null, "Mars/Olympus", "pw", null), "timezone");
        verify(tester, never()).test(any());
    }

    private static ConnectionTestRequest request(Integer port, String timezone, String password, Long datasourceId) {
        return new ConnectionTestRequest(datasourceId, DatabaseKind.POSTGRESQL, "db.example", port, "sample", "bi_reader",
                password, timezone);
    }

    private ConnectionSpec tested() {
        ArgumentCaptor<ConnectionSpec> spec = ArgumentCaptor.forClass(ConnectionSpec.class);
        verify(tester).test(spec.capture());
        return spec.getValue();
    }

    private void assertFieldErrors(ConnectionTestRequest request, String field) {
        assertThatThrownBy(() -> service.test(request)).isInstanceOfSatisfying(ValidationFailedException.class,
                e -> assertThat(e.fieldErrors()).extracting(FieldErrorItem::field).containsExactly(field));
    }
}
