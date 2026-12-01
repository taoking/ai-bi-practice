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
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.datasource.connect.ConnectionSpecLookup;
import org.aibi.datasource.connect.TargetGuard;
import org.aibi.datasource.test.ConnectionTestResult;
import org.aibi.datasource.test.ConnectionTester;
import org.springframework.stereotype.Service;

/**
 * Connection test of an unsaved form (US-11, US-12). Order: field checks (400) → stored datasource (404)
 * → metadata database guard → connect and check. Connection problems are a result (200), not an error.
 */
@Service
public class ConnectionTestService {

    static final String DEFAULT_TIMEZONE = "UTC";

    private final ConnectionSpecLookup storedDatasources;
    private final TargetGuard targetGuard;
    private final ConnectionTester tester;

    public ConnectionTestService(ConnectionSpecLookup storedDatasources, TargetGuard targetGuard, ConnectionTester tester) {
        this.storedDatasources = storedDatasources;
        this.targetGuard = targetGuard;
        this.tester = tester;
    }

    public ConnectionTestResult test(ConnectionTestRequest request) {
        ZoneId zone = validate(request);
        String password = request.password();
        if (request.datasourceId() != null) {
            ConnectionSpec stored = storedDatasources.find(request.datasourceId()).orElseThrow(() -> new ApiException(
                    ErrorCode.NOT_FOUND, null, new NotFoundDetails(NotFoundDetails.ResourceType.DATASOURCE)));
            if (password == null || password.isEmpty()) {
                password = stored.password();
            }
        }
        int port = request.port() != null ? request.port() : request.type().defaultPort();
        ConnectionSpec spec = new ConnectionSpec(request.type(), request.host(), port, request.database(),
                request.username(), password, zone);
        if (targetGuard.forbids(spec)) {
            return ConnectionTestResult.failed(ConnectionFailureReason.TARGET_FORBIDDEN, ConnectionTester.targetForbiddenMessage());
        }
        return tester.test(spec);
    }

    /** Checks Bean Validation cannot express; returns the session time zone. */
    private static ZoneId validate(ConnectionTestRequest request) {
        List<FieldErrorItem> errors = new ArrayList<>();
        if (request.type() == DatabaseKind.MYSQL) {
            errors.add(new FieldErrorItem("type", FieldErrorItem.INVALID_VALUE, "当前版本只支持 PostgreSQL"));
        }
        if (request.datasourceId() == null && (request.password() == null || request.password().isEmpty())) {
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
