package org.aibi.datasource;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.time.ZoneId;

import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;

import org.aibi.datasource.api.DatabaseKind;

/**
 * Field rules of the datasource requests that plain Bean Validation cannot express. As constraints they run while
 * the request body is resolved, so they come before the role check like every other 400 (PRD §2.5).
 * Field error code: {@code INVALID_VALUE}.
 */
final class DatasourceConstraints {

    static final String HOST = "^[A-Za-z0-9.-]{1,253}$";
    static final String HOST_MESSAGE = "只能是主机名或 IPv4，只允许字母、数字、.、-";
    static final String DB_IDENTIFIER = "^[A-Za-z0-9_$-]{1,64}$";
    static final String DB_IDENTIFIER_MESSAGE = "只允许字母、数字、_、-、$，长度 1～64";
    static final String NAME_MESSAGE = "名称去掉首尾空白后须为 1～64 个字符";
    static final String PORT_MESSAGE = "端口必须在 1～65535 之间";

    private DatasourceConstraints() {
    }

    /** IANA name that Java's {@code ZoneId} knows (openapi {@code Timezone}); {@code null} is valid. */
    @Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
    @Retention(RetentionPolicy.RUNTIME)
    @Documented
    @Constraint(validatedBy = IanaTimezone.Validator.class)
    @interface IanaTimezone {

        String message() default "不是有效的 IANA 时区名";

        Class<?>[] groups() default {};

        Class<? extends Payload>[] payload() default {};

        class Validator implements ConstraintValidator<IanaTimezone, String> {

            @Override
            public boolean isValid(String value, ConstraintValidatorContext context) {
                return value == null || ZoneId.getAvailableZoneIds().contains(value);
            }
        }
    }

    /** {@code MYSQL} arrives with US-15 in Sprint 2 (openapi {@code DatasourceType}); {@code null} is valid. */
    @Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
    @Retention(RetentionPolicy.RUNTIME)
    @Documented
    @Constraint(validatedBy = SupportedKind.Validator.class)
    @interface SupportedKind {

        String message() default "当前版本只支持 PostgreSQL";

        Class<?>[] groups() default {};

        Class<? extends Payload>[] payload() default {};

        class Validator implements ConstraintValidator<SupportedKind, DatabaseKind> {

            @Override
            public boolean isValid(DatabaseKind value, ConstraintValidatorContext context) {
                return value != DatabaseKind.MYSQL;
            }
        }
    }
}
