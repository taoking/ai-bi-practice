package org.aibi.common.error;

import java.io.IOException;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

/**
 * Writes an {@link ErrorBody} straight to the servlet response, for code that runs before Spring MVC
 * (Spring Security's entry point and access denied handler, size limit filter). Same body and headers as
 * {@link ErrorResponses}, so clients cannot tell which layer produced the error.
 */
@Component
public class ErrorResponseWriter {

    private static final Logger log = LoggerFactory.getLogger(ErrorResponseWriter.class);

    private final JsonMapper json;

    public ErrorResponseWriter(JsonMapper json) {
        this.json = json;
    }

    public void write(HttpServletRequest request, HttpServletResponse response, ErrorCode code) throws IOException {
        write(response, ErrorResponses.of(request, code, null, ErrorResponses.detailsForStatus(code), null, Map.of()));
    }

    public void write(HttpServletRequest request, HttpServletResponse response, ApiException ex) throws IOException {
        write(response, ErrorResponses.of(request, ex.code(), ex.getMessage(), ex.details(), null, ex.headers()));
    }

    private void write(HttpServletResponse response, ResponseEntity<ErrorBody> entity) throws IOException {
        if (response.isCommitted()) {
            log.warn("response already committed, cannot write error {}", entity.getBody().code());
            return;
        }
        response.resetBuffer();
        response.setStatus(entity.getStatusCode().value());
        entity.getHeaders().forEach((name, values) -> values.forEach(value -> response.setHeader(name, value)));
        response.setCharacterEncoding("UTF-8");
        response.getOutputStream().write(json.writeValueAsBytes(entity.getBody()));
        response.flushBuffer();
    }
}
