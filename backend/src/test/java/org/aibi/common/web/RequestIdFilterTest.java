package org.aibi.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.DispatcherType;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RequestIdFilterTest {

    private final RequestIdFilter filter = new RequestIdFilter();

    @ParameterizedTest
    @ValueSource(strings = {"a", "abc-123", "0123456789abcdef0123456789abcdef", "A-B-C"})
    void reusesAValidIncomingId(String incoming) {
        assertThat(RequestIdFilter.acceptOrGenerate(incoming)).isEqualTo(incoming);
    }

    @Test
    void acceptsExactly64CharactersButNot65() {
        String max = "a".repeat(64);
        assertThat(RequestIdFilter.acceptOrGenerate(max)).isEqualTo(max);
        assertThat(RequestIdFilter.acceptOrGenerate(max + "a")).matches("[0-9a-f]{32}");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"has space", "under_score", "semi;colon", "中文", "new\nline"})
    void generatesA32CharacterIdForMissingOrInvalidInput(String incoming) {
        assertThat(RequestIdFilter.acceptOrGenerate(incoming)).matches("[0-9a-f]{32}");
    }

    @Test
    void exposesTheIdInMdcHeaderAndAttributeAndClearsMdcAfterwards() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/x");
        request.addHeader(RequestIdFilter.HEADER, "req-1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> mdcDuringChain = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> mdcDuringChain.set(MDC.get(RequestIdFilter.MDC_KEY)));

        assertThat(mdcDuringChain).hasValue("req-1");
        assertThat(response.getHeader(RequestIdFilter.HEADER)).isEqualTo("req-1");
        assertThat(RequestIdFilter.currentId(request)).isEqualTo("req-1");
        assertThat(MDC.get(RequestIdFilter.MDC_KEY)).isNull();
    }

    @Test
    void clearsMdcEvenWhenTheChainThrows() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/x");

        try {
            filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
                throw new IllegalStateException("boom");
            });
        } catch (Exception expected) {
            // the exception itself is not the point
        }

        assertThat(MDC.get(RequestIdFilter.MDC_KEY)).isNull();
    }

    @Test
    void errorDispatchReusesTheIdOfTheOriginalRequestInsteadOfTheHeader() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/x");
        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> { });
        String original = RequestIdFilter.currentId(request);

        request.setDispatcherType(DispatcherType.ERROR);
        request.addHeader(RequestIdFilter.HEADER, "other-id");
        MockHttpServletResponse errorResponse = new MockHttpServletResponse();
        AtomicReference<String> mdcDuringError = new AtomicReference<>();
        filter.doFilter(request, errorResponse, (req, res) -> mdcDuringError.set(MDC.get(RequestIdFilter.MDC_KEY)));

        assertThat(original).matches("[0-9a-f]{32}");
        assertThat(mdcDuringError).hasValue(original);
        assertThat(errorResponse.getHeader(RequestIdFilter.HEADER)).isEqualTo(original);
    }
}
