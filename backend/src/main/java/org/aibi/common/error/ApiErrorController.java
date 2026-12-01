package org.aibi.common.error;

import java.util.Map;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Replaces Boot's {@code BasicErrorController} for errors that never reach Spring MVC's exception
 * handling: exceptions thrown by servlet filters and {@code response.sendError(...)} calls. Without it
 * those would render Boot's default {@code {timestamp, status, error, path}} body instead of
 * {@link ErrorBody}.
 *
 * <p>An {@link ApiException} thrown by a filter keeps its own code, status, message, details and headers
 * (the container reports every filter exception as 500). Spring Security permits the ERROR dispatch, so
 * this controller is reached for anonymous requests too ({@code auth.SecurityConfig}).
 */
@RestController
public class ApiErrorController implements ErrorController {

    private static final Logger log = LoggerFactory.getLogger(ApiErrorController.class);

    @RequestMapping("${server.error.path:/error}")
    ResponseEntity<ErrorBody> error(HttpServletRequest request) {
        Throwable exception = request.getAttribute(RequestDispatcher.ERROR_EXCEPTION) instanceof Throwable t ? t : null;
        ApiException api = findApiException(exception);
        if (api != null) {
            if (api.code().status().is5xxServerError()) {
                log.error("request failed outside Spring MVC with {}", api.code(), LogSafeExceptions.redact(api));
            } else {
                log.debug("request rejected outside Spring MVC with {}", api.code(), LogSafeExceptions.redact(api));
            }
            return ErrorResponses.of(request, api.code(), api.getMessage(), api.details(), null, api.headers());
        }
        // No status attribute: the client requested the error path directly, which is not an API.
        int status = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE) instanceof Integer code ? code : 404;
        ErrorCode code = ErrorResponses.codeForStatus(status);
        if (code == ErrorCode.INTERNAL_ERROR) {
            log.error("request failed outside Spring MVC with status {}", status, LogSafeExceptions.redact(exception));
        }
        return ErrorResponses.of(request, code, null, ErrorResponses.detailsForStatus(code), null, Map.of());
    }

    /** The container may wrap the filter's exception (e.g. in a {@code ServletException}). */
    static ApiException findApiException(Throwable exception) {
        for (Throwable current = exception; current != null; current = current.getCause()) {
            if (current instanceof ApiException api) {
                return api;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return null;
    }
}
