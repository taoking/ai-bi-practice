package org.aibi.common.error;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import org.aibi.common.web.RequestIdFilter;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/** Builds {@link ErrorBody} responses so every error path renders the same JSON. */
public final class ErrorResponses {

    private ErrorResponses() {
    }

    public static ResponseEntity<ErrorBody> of(HttpServletRequest request, ErrorCode code) {
        return of(request, code, null, null, null, Map.of());
    }

    /**
     * @param message {@code null} uses the code's default; {@code INTERNAL_ERROR} always uses the default
     *                so nothing internal leaks (PRD §2.4)
     */
    public static ResponseEntity<ErrorBody> of(HttpServletRequest request, ErrorCode code, String message,
            Object details, List<FieldErrorItem> fieldErrors, Map<String, String> headers) {
        String requestId = requestId(request);
        String text = message == null || code == ErrorCode.INTERNAL_ERROR ? code.defaultMessage() : message;
        HttpHeaders httpHeaders = new HttpHeaders();
        headers.forEach(httpHeaders::set);
        httpHeaders.set(RequestIdFilter.HEADER, requestId);
        // A preset Content-Type makes Spring skip Accept negotiation, so the body is JSON even for Accept: text/html.
        return ResponseEntity.status(code.status())
                .headers(httpHeaders)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ErrorBody(code, text, requestId, details, fieldErrors));
    }

    /** Maps a bare HTTP status (from the servlet container or a framework exception) to an error code. */
    public static ErrorCode codeForStatus(int status) {
        return switch (status) {
            case 400 -> ErrorCode.BAD_REQUEST;
            case 401 -> ErrorCode.UNAUTHENTICATED;
            case 403 -> ErrorCode.FORBIDDEN;
            case 404 -> ErrorCode.NOT_FOUND;
            case 405 -> ErrorCode.METHOD_NOT_ALLOWED;
            case 413 -> ErrorCode.PAYLOAD_TOO_LARGE;
            case 415 -> ErrorCode.UNSUPPORTED_MEDIA_TYPE;
            default -> status >= 400 && status < 500 ? ErrorCode.BAD_REQUEST : ErrorCode.INTERNAL_ERROR;
        };
    }

    /** Default details for a code mapped from a bare status: a 404 there always means an unknown path. */
    public static Object detailsForStatus(ErrorCode code) {
        return code == ErrorCode.NOT_FOUND ? NotFoundDetails.API : null;
    }

    private static String requestId(HttpServletRequest request) {
        String id = RequestIdFilter.currentId(request);
        if (id == null) {
            id = MDC.get(RequestIdFilter.MDC_KEY);
        }
        // Only reachable when the filter did not run (e.g. a unit test); the header above still matches.
        return id != null ? id : UUID.randomUUID().toString().replace("-", "");
    }
}
