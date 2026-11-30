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
 */
@RestController
public class ApiErrorController implements ErrorController {

    private static final Logger log = LoggerFactory.getLogger(ApiErrorController.class);

    @RequestMapping("${server.error.path:/error}")
    ResponseEntity<ErrorBody> error(HttpServletRequest request) {
        // No status attribute: the client requested the error path directly, which is not an API.
        int status = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE) instanceof Integer code ? code : 404;
        Object exception = request.getAttribute(RequestDispatcher.ERROR_EXCEPTION);
        ErrorCode code = ErrorResponses.codeForStatus(status);
        if (code == ErrorCode.INTERNAL_ERROR) {
            log.error("request failed outside Spring MVC with status {}", status,
                    exception instanceof Throwable t ? t : null);
        }
        return ErrorResponses.of(request, code, null, ErrorResponses.detailsForStatus(code), null, Map.of());
    }
}
