package org.aibi.common.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedReader;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.http.HttpServletRequest;

import org.aibi.common.error.ErrorResponseWriter;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** {@link RequestSizeLimitFilter} without a server; the real-HTTP cases are in {@code RequestSizeLimitIT}. */
class RequestSizeLimitFilterTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int LIMIT = 100;

    private final RequestSizeLimitFilter filter = new RequestSizeLimitFilter(LIMIT, new ErrorResponseWriter(JSON));

    @Test
    void declaredLengthAboveTheLimitIs413WithoutCallingTheChain() throws Exception {
        MockHttpServletRequest request = post(LIMIT + 1, true);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<ServletRequest> passed = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> passed.set(req));

        assertThat(passed.get()).isNull();
        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentType()).startsWith("application/json");
        JsonNode body = JSON.readTree(response.getContentAsString());
        assertThat(body.get("code").asString()).isEqualTo("PAYLOAD_TOO_LARGE");
        assertThat(body.get("requestId").asString()).isEqualTo(response.getHeader("X-Request-Id"));
    }

    @Test
    void bodyOfExactlyTheLimitIsReadCompletely() throws Exception {
        assertThat(readAll(post(LIMIT, true))).isEqualTo(LIMIT);
        assertThat(readAll(post(LIMIT, false))).isEqualTo(LIMIT);
    }

    @Test
    void chunkedBodyPastTheLimitFailsWhileReading() {
        MockHttpServletRequest request = post(LIMIT + 1, false);

        assertThatThrownBy(() -> readAll(request)).isInstanceOf(PayloadTooLargeException.class);
    }

    @Test
    void singleByteReadsAreCountedToo() {
        MockHttpServletRequest request = post(LIMIT + 1, false);
        FilterChain chain = (req, res) -> {
            InputStream in = req.getInputStream();
            while (in.read() >= 0) {
                // drain
            }
        };

        assertThatThrownBy(() -> filter.doFilter(request, new MockHttpServletResponse(), chain))
                .isInstanceOf(PayloadTooLargeException.class);
    }

    @Test
    void readerIsLimitedLikeTheStream() {
        MockHttpServletRequest request = post(LIMIT + 1, false);
        FilterChain chain = (req, res) -> {
            BufferedReader reader = req.getReader();
            char[] buffer = new char[16];
            while (reader.read(buffer) >= 0) {
                // drain
            }
        };

        assertThatThrownBy(() -> filter.doFilter(request, new MockHttpServletResponse(), chain))
                .isInstanceOf(PayloadTooLargeException.class);
    }

    @Test
    void limitMustBePositive() {
        assertThatThrownBy(() -> new RequestSizeLimitFilter(0, new ErrorResponseWriter(JSON)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private int readAll(HttpServletRequest request) throws Exception {
        int[] total = new int[1];
        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            byte[] buffer = new byte[7];
            InputStream in = req.getInputStream();
            for (int n; (n = in.read(buffer, 0, buffer.length)) >= 0; ) {
                total[0] += n;
            }
        });
        return total[0];
    }

    /** A POST with {@code size} bytes of body; without a declared length it looks like a chunked request. */
    private static MockHttpServletRequest post(int size, boolean declareLength) {
        MockHttpServletRequest request = declareLength ? new MockHttpServletRequest() : new MockHttpServletRequest() {
            @Override
            public int getContentLength() {
                return -1;
            }

            @Override
            public long getContentLengthLong() {
                return -1;
            }
        };
        request.setMethod("POST");
        request.setContentType("application/json");
        request.setCharacterEncoding("UTF-8");
        request.setContent(new byte[size]);
        return request;
    }
}
