package org.aibi.common.error;

/**
 * One entry of {@code ErrorBody.fieldErrors} (openapi.yaml {@code FieldError}).
 *
 * @param field   JSON path such as {@code filters[0].values}; query parameters use the parameter name
 * @param code    field-level reason, e.g. {@link #REQUIRED}; the frontend only shows {@code message}
 * @param message Chinese message for the user
 */
public record FieldErrorItem(String field, String code, String message) {

    public static final String REQUIRED = "REQUIRED";
    public static final String SIZE = "SIZE";
    public static final String PATTERN = "PATTERN";
    public static final String RANGE = "RANGE";
    public static final String INVALID_VALUE = "INVALID_VALUE";
    /** The operation is not allowed on the signed-in user itself (openapi {@code FieldError.code}). */
    public static final String SELF_OPERATION = "SELF_OPERATION";
    /** The field cannot change after creation, e.g. a datasource's {@code type}. */
    public static final String IMMUTABLE = "IMMUTABLE";
    /** A datasource's connection target changed, so the password must be entered again ({@code field = password}). */
    public static final String REENTRY_REQUIRED = "REENTRY_REQUIRED";
    /** The field's type is incompatible with the operation (e.g. enumerating values of an {@code UNKNOWN} field). */
    public static final String TYPE_MISMATCH = "TYPE_MISMATCH";
    /** A dashboard adds an invisible chart or configures a cross filter on one. */
    public static final String NOT_VISIBLE = "NOT_VISIBLE";
    /** A dashboard filter or cross filter would open data of a datasource the EDITOR may not use (PRD US-95). */
    public static final String NOT_GRANTED = "NOT_GRANTED";
}
