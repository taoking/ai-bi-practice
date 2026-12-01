package org.aibi.common.error;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.ElementKind;
import jakarta.validation.Path;

import org.aibi.common.crypto.CredentialDecryptException;
import org.aibi.common.web.PayloadTooLargeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.core.MethodParameter;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.util.StringUtils;
import org.springframework.validation.Errors;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.validation.method.ParameterErrors;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.ErrorResponse;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DatabindException;

/**
 * Turns every exception that reaches Spring MVC into an {@link ErrorBody} (架构 §2.5.4).
 *
 * <p>Ownership rule (架构 §5.4): later issues only add branches here, they do not change existing
 * mappings. {@code DataIntegrityViolationException} has no branch: services translate the cases they know
 * (duplicate names, foreign keys on delete and on insert); the rest is a 500 from the fallback.
 * {@code VersionConflictException} is an {@link ApiException} and needs no branch of its own.
 * Every exception logged here goes through {@link LogSafeExceptions} (架构 §2.10).
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    static final String INVALID_VALUE_MESSAGE = "取值不合法";

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ErrorBody> apiException(ApiException ex, HttpServletRequest request) {
        if (ex.code().status().is5xxServerError()) {
            log.error("request failed with {}", ex.code(), LogSafeExceptions.redact(ex));
        } else {
            log.debug("request rejected with {}", ex.code(), LogSafeExceptions.redact(ex));
        }
        return ErrorResponses.of(request, ex.code(), ex.getMessage(), ex.details(), null, ex.headers());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ErrorBody> notReadable(HttpMessageNotReadableException ex, HttpServletRequest request) {
        // A chunked body that went past the limit fails inside the body reader (架构 §2.5.2 ②): 413, not 400.
        if (findCause(ex, PayloadTooLargeException.class) != null) {
            return payloadTooLarge(request);
        }
        log.debug("unreadable request body", ex);
        DatabindException mapping = findCause(ex, DatabindException.class);
        if (mapping != null && !mapping.getPath().isEmpty()) {
            FieldErrorItem item = new FieldErrorItem(
                    jsonPath(mapping.getPath()), FieldErrorItem.INVALID_VALUE, INVALID_VALUE_MESSAGE);
            return validationFailed(request, List.of(item));
        }
        return ErrorResponses.of(request, ErrorCode.BAD_REQUEST);
    }

    /** The body limit hit outside a message converter, e.g. code reading the request stream itself. */
    @ExceptionHandler(PayloadTooLargeException.class)
    ResponseEntity<ErrorBody> payloadTooLarge(HttpServletRequest request) {
        return ErrorResponses.of(request, ErrorCode.PAYLOAD_TOO_LARGE);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ErrorBody> argumentNotValid(MethodArgumentNotValidException ex, HttpServletRequest request) {
        return validationFailed(request, fromErrors(ex.getBindingResult()));
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    ResponseEntity<ErrorBody> handlerMethodValidation(HandlerMethodValidationException ex, HttpServletRequest request) {
        List<FieldErrorItem> items = new ArrayList<>();
        for (ParameterValidationResult result : ex.getParameterValidationResults()) {
            if (result instanceof ParameterErrors errors) {
                items.addAll(fromErrors(errors));
                continue;
            }
            String field = parameterName(result.getMethodParameter());
            if (result.getContainerIndex() != null) {
                field += "[" + result.getContainerIndex() + "]";
            } else if (result.getContainerKey() != null) {
                field += "[" + result.getContainerKey() + "]";
            }
            for (MessageSourceResolvable error : result.getResolvableErrors()) {
                items.add(new FieldErrorItem(field, fieldCode(error.getCodes()), error.getDefaultMessage()));
            }
        }
        return validationFailed(request, items);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    ResponseEntity<ErrorBody> constraintViolation(ConstraintViolationException ex, HttpServletRequest request) {
        Set<ConstraintViolation<?>> violations = ex.getConstraintViolations();
        List<FieldErrorItem> items = new ArrayList<>();
        if (violations != null) {
            for (ConstraintViolation<?> violation : violations) {
                String constraint = violation.getConstraintDescriptor().getAnnotation().annotationType().getSimpleName();
                items.add(new FieldErrorItem(
                        violationPath(violation.getPropertyPath()), fieldCode(constraint), violation.getMessage()));
            }
        }
        return validationFailed(request, items);
    }

    @ExceptionHandler({MissingServletRequestParameterException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ErrorBody> badRequest(Exception ex, HttpServletRequest request) {
        log.debug("bad request", ex);
        return ErrorResponses.of(request, ErrorCode.BAD_REQUEST);
    }

    @ExceptionHandler({NoHandlerFoundException.class, NoResourceFoundException.class})
    ResponseEntity<ErrorBody> noHandler(Exception ex, HttpServletRequest request) {
        return ErrorResponses.of(request, ErrorCode.NOT_FOUND, null, NotFoundDetails.API, null, Map.of());
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<ErrorBody> methodNotAllowed(HttpRequestMethodNotSupportedException ex, HttpServletRequest request) {
        Set<HttpMethod> supported = ex.getSupportedHttpMethods();
        Map<String, String> headers = supported == null || supported.isEmpty()
                ? Map.of()
                : Map.of(HttpHeaders.ALLOW, StringUtils.collectionToCommaDelimitedString(
                        supported.stream().map(HttpMethod::name).toList()));
        return ErrorResponses.of(request, ErrorCode.METHOD_NOT_ALLOWED, null, null, null, headers);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<ErrorBody> unsupportedMediaType(HttpMediaTypeNotSupportedException ex, HttpServletRequest request) {
        return ErrorResponses.of(request, ErrorCode.UNSUPPORTED_MEDIA_TYPE);
    }

    /** Method security (role annotations, 架构 §2.5.3) denied the call: 403 {@code FORBIDDEN}. */
    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<ErrorBody> accessDenied(AccessDeniedException ex, HttpServletRequest request) {
        log.debug("access denied by method security", ex);
        return ErrorResponses.of(request, ErrorCode.FORBIDDEN);
    }

    /** Method security found no authentication at all, e.g. a role annotation reached without the URL rules. */
    @ExceptionHandler(AuthenticationException.class)
    ResponseEntity<ErrorBody> unauthenticated(AuthenticationException ex, HttpServletRequest request) {
        log.debug("authentication required", ex);
        return ErrorResponses.of(request, ErrorCode.UNAUTHENTICATED);
    }

    /** Validation done in code, e.g. the list parameters of PRD §2.6 ({@code PageQuery}). */
    @ExceptionHandler(ValidationFailedException.class)
    ResponseEntity<ErrorBody> validationFailedInCode(ValidationFailedException ex, HttpServletRequest request) {
        return validationFailed(request, ex.fieldErrors());
    }

    /**
     * Optimistic lock failure that was not translated by {@code OptimisticLocks}: still 409, but without
     * {@code details.currentVersion}, which only the thrower can look up (架构 §2.5.4). Logged as a warning
     * so the missing translation gets fixed.
     */
    @ExceptionHandler(OptimisticLockingFailureException.class)
    ResponseEntity<ErrorBody> optimisticLock(OptimisticLockingFailureException ex, HttpServletRequest request) {
        log.warn("optimistic lock failure without current version; use OptimisticLocks in the service",
                LogSafeExceptions.redact(ex));
        return ErrorResponses.of(request, ErrorCode.VERSION_CONFLICT);
    }

    /**
     * A stored datasource password could not be decrypted (架构 §2.9, PRD US-13): 500 with the contract's hint to
     * check the key or enter the password again. The exception carries no secret.
     */
    @ExceptionHandler(CredentialDecryptException.class)
    ResponseEntity<ErrorBody> credentialDecrypt(CredentialDecryptException ex, HttpServletRequest request) {
        log.error("datasource password could not be decrypted: {}", ex.getMessage());
        return ErrorResponses.of(request, ErrorCode.CREDENTIAL_DECRYPT_FAILED);
    }

    /**
     * Fallback. Framework exceptions that carry an HTTP status (Spring's {@link ErrorResponse}, e.g. 406)
     * keep a matching code; everything else is a 500 whose details go to the log only. Database errors are logged
     * without their messages ({@link LogSafeExceptions}): a CHECK or NOT NULL violation on {@code datasource}
     * would otherwise write the row, password ciphertext included, to the log (架构 §2.10, #82).
     */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ErrorBody> unexpected(Exception ex, HttpServletRequest request) {
        if (ex instanceof ErrorResponse response && !response.getStatusCode().is5xxServerError()) {
            ErrorCode code = ErrorResponses.codeForStatus(response.getStatusCode().value());
            log.debug("request rejected by framework with {}", response.getStatusCode(),
                    LogSafeExceptions.redact(ex));
            return ErrorResponses.of(request, code, null, ErrorResponses.detailsForStatus(code), null, Map.of());
        }
        log.error("unexpected error", LogSafeExceptions.redact(ex));
        return ErrorResponses.of(request, ErrorCode.INTERNAL_ERROR);
    }

    private static ResponseEntity<ErrorBody> validationFailed(HttpServletRequest request, List<FieldErrorItem> items) {
        return ErrorResponses.of(request, ErrorCode.VALIDATION_FAILED, null, null, items, Map.of());
    }

    private static List<FieldErrorItem> fromErrors(Errors result) {
        List<FieldErrorItem> items = new ArrayList<>();
        for (ObjectError error : result.getAllErrors()) {
            if (error instanceof FieldError fieldError) {
                // A binding failure (type conversion) carries a technical English message; never expose it.
                String message = fieldError.isBindingFailure() ? INVALID_VALUE_MESSAGE : fieldError.getDefaultMessage();
                String code = fieldError.isBindingFailure() ? FieldErrorItem.INVALID_VALUE : fieldCode(fieldError.getCodes());
                items.add(new FieldErrorItem(fieldError.getField(), code, message));
            } else {
                // Class-level constraint: no single field, the empty path stands for the whole body.
                items.add(new FieldErrorItem("", fieldCode(error.getCodes()), error.getDefaultMessage()));
            }
        }
        return items;
    }

    /** Spring's last message code of a constraint error is the bare constraint name, e.g. {@code NotBlank}. */
    private static String fieldCode(String[] codes) {
        return codes == null || codes.length == 0 ? FieldErrorItem.INVALID_VALUE : fieldCode(codes[codes.length - 1]);
    }

    static String fieldCode(String constraint) {
        return switch (constraint) {
            case "NotNull", "NotBlank", "NotEmpty" -> FieldErrorItem.REQUIRED;
            case "Size", "Length", "TrimmedLength", "CodePointLength" -> FieldErrorItem.SIZE;
            case "Pattern", "Email" -> FieldErrorItem.PATTERN;
            case "Min", "Max", "DecimalMin", "DecimalMax", "Positive", "PositiveOrZero",
                    "Negative", "NegativeOrZero", "Range", "Digits" -> FieldErrorItem.RANGE;
            default -> FieldErrorItem.INVALID_VALUE;
        };
    }

    private static String parameterName(MethodParameter parameter) {
        RequestParam requestParam = parameter.getParameterAnnotation(RequestParam.class);
        if (requestParam != null && StringUtils.hasText(requestParam.name())) {
            return requestParam.name();
        }
        PathVariable pathVariable = parameter.getParameterAnnotation(PathVariable.class);
        if (pathVariable != null && StringUtils.hasText(pathVariable.name())) {
            return pathVariable.name();
        }
        String name = parameter.getParameterName();
        return name != null ? name : "arg" + parameter.getParameterIndex();
    }

    /**
     * Converts a Bean Validation path of a validated method ({@code create.request.filters[0].values}) to the
     * JSON path of the offending value ({@code filters[0].values}). A bare parameter keeps its name.
     */
    static String violationPath(Path path) {
        List<Path.Node> nodes = new ArrayList<>();
        path.forEach(nodes::add);
        StringBuilder json = new StringBuilder();
        String parameterName = null;
        for (Path.Node node : nodes) {
            if (node.getKind() == ElementKind.METHOD || node.getKind() == ElementKind.CONSTRUCTOR
                    || node.getKind() == ElementKind.RETURN_VALUE || node.getKind() == ElementKind.CROSS_PARAMETER) {
                continue;
            }
            if (node.getKind() == ElementKind.PARAMETER) {
                parameterName = node.getName();
                continue;
            }
            if (node.isInIterable()) {
                json.append('[').append(node.getIndex() != null ? node.getIndex() : node.getKey()).append(']');
            }
            // Container elements (List<@NotBlank String>) only add the index, their name is "<list element>".
            if (node.getName() != null && node.getKind() != ElementKind.CONTAINER_ELEMENT) {
                if (!json.isEmpty()) {
                    json.append('.');
                }
                json.append(node.getName());
            }
        }
        if (json.isEmpty()) {
            return parameterName != null ? parameterName : "";
        }
        return json.toString();
    }

    static String jsonPath(List<JacksonException.Reference> references) {
        StringBuilder json = new StringBuilder();
        for (JacksonException.Reference reference : references) {
            if (reference.getPropertyName() != null) {
                if (!json.isEmpty()) {
                    json.append('.');
                }
                json.append(reference.getPropertyName());
            } else if (reference.getIndex() >= 0) {
                json.append('[').append(reference.getIndex()).append(']');
            }
        }
        return json.toString();
    }

    private static <T extends Throwable> T findCause(Throwable ex, Class<T> type) {
        for (Throwable current = ex; current != null; current = current.getCause()) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return null;
    }
}
