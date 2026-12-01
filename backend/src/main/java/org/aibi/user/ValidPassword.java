package org.aibi.user;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;

/**
 * The password rule of PRD US-05 ({@link PasswordPolicy}) as a Bean Validation constraint, so that a bad password
 * is 400 {@code VALIDATION_FAILED} during argument resolution, before the role check (PRD §2.5). Not
 * {@code @Size}: that counts UTF-16 units, the rule counts characters (code points) like the frontend.
 * {@code null} is valid; combine with {@code @NotNull}.
 */
@Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Constraint(validatedBy = ValidPassword.Validator.class)
public @interface ValidPassword {

    String message() default PasswordPolicy.MESSAGE;

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};

    /** Delegates to {@link PasswordPolicy}; the message never contains the password. */
    class Validator implements ConstraintValidator<ValidPassword, String> {

        @Override
        public boolean isValid(String value, ConstraintValidatorContext context) {
            return value == null || PasswordPolicy.violation(value).isEmpty();
        }
    }
}
