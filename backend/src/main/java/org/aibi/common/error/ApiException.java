package org.aibi.common.error;

import java.util.Map;
import java.util.Objects;

/**
 * A business error that maps directly to an {@link ErrorBody} (PRD §2.4).
 *
 * <p>{@code details} must follow the structure the contract defines for the code (openapi.yaml
 * {@code ErrorCode} table); it is serialized as-is. {@code headers} are added to the response
 * (for example {@code Retry-After} with {@code LOGIN_RATE_LIMITED}). Never put passwords, SQL
 * parameter values or other secrets into the message or details: both are sent to the client.
 */
public class ApiException extends RuntimeException {

    private final ErrorCode code;
    private final transient Object details;
    private final Map<String, String> headers;

    public ApiException(ErrorCode code) {
        this(code, null, null, Map.of(), null);
    }

    public ApiException(ErrorCode code, String message) {
        this(code, message, null, Map.of(), null);
    }

    public ApiException(ErrorCode code, String message, Object details) {
        this(code, message, details, Map.of(), null);
    }

    public ApiException(ErrorCode code, String message, Object details, Map<String, String> headers) {
        this(code, message, details, headers, null);
    }

    /**
     * @param message client-facing message; {@code null} uses {@link ErrorCode#defaultMessage()}
     * @param details contract-defined details object, or {@code null}
     * @param headers extra response headers, never {@code null}
     * @param cause   logged only, never sent to the client
     */
    public ApiException(ErrorCode code, String message, Object details, Map<String, String> headers, Throwable cause) {
        super(message != null ? message : Objects.requireNonNull(code, "code").defaultMessage(), cause);
        this.code = code;
        this.details = details;
        this.headers = Map.copyOf(headers);
    }

    public ErrorCode code() {
        return code;
    }

    public Object details() {
        return details;
    }

    public Map<String, String> headers() {
        return headers;
    }
}
