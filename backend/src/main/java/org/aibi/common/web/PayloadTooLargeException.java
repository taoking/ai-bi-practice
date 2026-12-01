package org.aibi.common.web;

import java.io.IOException;

/**
 * Thrown while reading a request body without {@code Content-Length} (chunked) once it exceeds
 * {@code BI_MAX_REQUEST_BYTES} (架构 §2.5.2 ②). An {@link IOException} so that it travels through body readers
 * such as Jackson; {@code GlobalExceptionHandler} finds it in the cause chain and answers 413
 * {@code PAYLOAD_TOO_LARGE}.
 */
public class PayloadTooLargeException extends IOException {

    public PayloadTooLargeException(long maxBytes) {
        super("request body exceeds " + maxBytes + " bytes");
    }
}
