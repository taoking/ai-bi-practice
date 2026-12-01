package org.aibi.common.error;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** Filter exceptions on the ERROR dispatch; the real-HTTP path is in SecurityChainIT and ErrorHandlingIT. */
class ApiErrorControllerTest {

    private final ApiErrorController controller = new ApiErrorController();

    @Test
    void apiExceptionWrappedByTheContainerKeepsItsCode() {
        MockHttpServletRequest request = errorRequest(500,
                new ServletException("wrapped", new ApiException(ErrorCode.CSRF_INVALID)));

        var response = controller.error(request);

        assertThat(response.getStatusCode().value()).isEqualTo(403);
        assertThat(response.getBody().code()).isEqualTo(ErrorCode.CSRF_INVALID);
    }

    @Test
    void otherExceptionsAre500() {
        var response = controller.error(errorRequest(500, new IllegalStateException("secret")));

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getBody().message()).isEqualTo("服务器内部错误");
    }

    @Test
    void sendErrorWithoutExceptionMapsTheStatus() {
        assertThat(controller.error(errorRequest(401, null)).getBody().code()).isEqualTo(ErrorCode.UNAUTHENTICATED);
    }

    private static MockHttpServletRequest errorRequest(int status, Throwable exception) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/error");
        request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, status);
        if (exception != null) {
            request.setAttribute(RequestDispatcher.ERROR_EXCEPTION, exception);
        }
        return request;
    }
}
