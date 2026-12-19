package org.aibi.datasource;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.datasource.api.ConnectionFailureReason;
import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.datasource.connect.ConnectionSpecLookup;
import org.aibi.datasource.connect.StoredPasswords;
import org.aibi.datasource.connect.StoredTarget;
import org.aibi.datasource.connect.TargetGuard;
import org.aibi.datasource.test.ConnectionTestResult;
import org.aibi.datasource.test.ConnectionTester;
import org.springframework.stereotype.Service;

/**
 * Connection test of an unsaved form (US-11, US-12). Order of openapi {@code testDatasourceConnection}: field
 * checks (400) → stored datasource (404) → changed target with an empty password (400 {@code REENTRY_REQUIRED},
 * 架构 §2.7.6) → metadata database guard → stored password (500 {@code CREDENTIAL_DECRYPT_FAILED}) → connect and
 * check. Connection problems are a result (200), not an error.
 */
@Service
public class ConnectionTestService {

    static final String DEFAULT_TIMEZONE = "UTC";

    private final ConnectionSpecLookup storedDatasources;
    private final StoredPasswords passwords;
    private final TargetGuard targetGuard;
    private final ConnectionTester tester;

    public ConnectionTestService(ConnectionSpecLookup storedDatasources, StoredPasswords passwords, TargetGuard targetGuard,
            ConnectionTester tester) {
        this.storedDatasources = storedDatasources;
        this.passwords = passwords;
        this.targetGuard = targetGuard;
        this.tester = tester;
    }

    public ConnectionTestResult test(ConnectionTestRequest request) {
        ZoneId zone = validate(request);
        int port = request.port() != null ? request.port() : request.type().defaultPort();
        ConnectionIdentity target = new ConnectionIdentity(request.host(), port, request.database(), request.username());
        StoredTarget stored = null;
        if (request.datasourceId() != null) {
            stored = storedDatasources.find(request.datasourceId()).orElseThrow(() -> new ApiException(
                    ErrorCode.NOT_FOUND, null, new NotFoundDetails(NotFoundDetails.ResourceType.DATASOURCE)));
            // Compare before anything else touches the stored password (#73).
            passwords.requireSameTargetOrPassword(stored, request.type(), target, request.password());
        }
        long started = System.nanoTime();
        var failure = targetGuard.failure(target);
        if (failure.isPresent()) {
            if (failure.get() == ConnectionFailureReason.TIMEOUT) {
                return ConnectionTestResult.failed(failure.get(), tester.timeoutMessage());
            }
            if (failure.get() == ConnectionFailureReason.HOST_UNREACHABLE) {
                return ConnectionTestResult.failed(failure.get(), ConnectionTester.HOST_UNREACHABLE_MESSAGE);
            }
            return ConnectionTestResult.failed(ConnectionFailureReason.TARGET_FORBIDDEN, ConnectionTester.targetForbiddenMessage());
        }
        String password = stored == null
                ? request.password()
                : passwords.resolvePassword(stored, request.type(), target, request.password());
        ConnectionSpec spec = new ConnectionSpec(request.type(), target.host(), target.port(), target.database(),
                target.username(), password, zone);
        return tester.test(spec, started);
    }

    /** Checks Bean Validation cannot express; returns the session time zone. */
    private static ZoneId validate(ConnectionTestRequest request) {
        List<FieldErrorItem> errors = new ArrayList<>();
        if (request.datasourceId() == null && StoredPasswords.isEmpty(request.password())) {
            errors.add(new FieldErrorItem("password", FieldErrorItem.REQUIRED, "不能为空"));
        }
        String timezone = request.timezone() == null ? DEFAULT_TIMEZONE : request.timezone();
        if (!ZoneId.getAvailableZoneIds().contains(timezone)) {
            errors.add(new FieldErrorItem("timezone", FieldErrorItem.INVALID_VALUE, "不是有效的 IANA 时区名"));
        }
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
        return ZoneId.of(timezone);
    }
}
