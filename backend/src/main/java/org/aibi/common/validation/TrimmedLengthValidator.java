package org.aibi.common.validation;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

/** Checks {@link TrimmedLength}. */
public class TrimmedLengthValidator implements ConstraintValidator<TrimmedLength, String> {

    static final String NUL_MESSAGE = "包含不允许的字符";

    private int min;
    private int max;

    @Override
    public void initialize(TrimmedLength annotation) {
        this.min = annotation.min();
        this.max = annotation.max();
    }

    @Override
    public boolean isValid(String value, ConstraintValidatorContext context) {
        if (value == null) {
            return true;
        }
        if (value.indexOf('\u0000') >= 0) {
            context.disableDefaultConstraintViolation();
            context.buildConstraintViolationWithTemplate(NUL_MESSAGE).addConstraintViolation();
            return false;
        }
        String stripped = value.strip();
        int length = stripped.codePointCount(0, stripped.length());
        return length >= min && length <= max;
    }
}
