package org.aibi.common.error;

import java.util.List;

/**
 * 400 {@code VALIDATION_FAILED} with {@code fieldErrors}, for validation done in code rather than by Bean
 * Validation (e.g. the list parameters {@code page}, {@code size}, {@code sort}, {@code q}, PRD §2.6).
 */
public class ValidationFailedException extends RuntimeException {

    private final List<FieldErrorItem> fieldErrors;

    public ValidationFailedException(List<FieldErrorItem> fieldErrors) {
        super(ErrorCode.VALIDATION_FAILED.defaultMessage());
        if (fieldErrors == null || fieldErrors.isEmpty()) {
            throw new IllegalArgumentException("fieldErrors must not be empty");
        }
        this.fieldErrors = List.copyOf(fieldErrors);
    }

    public List<FieldErrorItem> fieldErrors() {
        return fieldErrors;
    }
}
