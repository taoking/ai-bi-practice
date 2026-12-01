package org.aibi.common.validation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;

/**
 * Length rule of name fields (PRD §2.8, openapi {@code Name}): after stripping leading and trailing white space
 * the text has {@code min}..{@code max} characters, counted as Unicode code points like the frontend and
 * PostgreSQL's {@code length()} do (an emoji is one character, not two as {@code @Size} would count). Text with
 * a NUL character is rejected too: PostgreSQL cannot store it.
 *
 * <p>{@code null} is valid; combine with {@code @NotNull}. The field error code is {@code SIZE}.
 * The service must save the stripped value.
 */
@Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Constraint(validatedBy = TrimmedLengthValidator.class)
public @interface TrimmedLength {

    int min() default 1;

    int max();

    String message() default "去掉首尾空白后长度须为 {min}～{max} 个字符";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
