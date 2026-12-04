package dev.rosetta.expenseflow.exception;

import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.ApiErrorResponse;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.FieldViolation;
import jakarta.persistence.OptimisticLockException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.core.MethodParameter;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.validation.FieldError;
import org.springframework.validation.method.ParameterErrors;
import org.springframework.validation.method.ParameterValidationResult;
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
import org.springframework.web.servlet.resource.NoResourceFoundException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.exc.UnrecognizedPropertyException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private static final String SQLSTATE_UNIQUE_VIOLATION = "23505";
    private static final String SQLSTATE_CHECK_VIOLATION_H2 = "23513";
    private static final String SQLSTATE_CHECK_VIOLATION_PG = "23514";

    @ExceptionHandler(DomainException.class)
    public ResponseEntity<ApiErrorResponse> handleDomain(DomainException ex, HttpServletRequest req) {
        if (ex.getStatus().is5xxServerError()) {
            log.error("Domain failure [code={}, category={}] on {}", ex.getCode(), ex.getCategory(), requestPath(req));
        }
        return buildError(ex.getStatus(), ex.getCode(), ex.getCategory(), ex.getMessage(), List.of(), req);
    }

    @ExceptionHandler({ObjectOptimisticLockingFailureException.class, OptimisticLockException.class})
    public ResponseEntity<ApiErrorResponse> handleOptimisticLock(Exception ex, HttpServletRequest req) {
        return buildError(HttpStatus.CONFLICT, "OPTIMISTIC_LOCK_CONFLICT", "CONCURRENCY",
                "Optimistic lock conflict", List.of(), req);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiErrorResponse> handleMethodArgumentNotValid(
            MethodArgumentNotValidException ex, HttpServletRequest req) {
        List<FieldViolation> violations = new ArrayList<>();
        for (FieldError fe : ex.getBindingResult().getFieldErrors()) {
            violations.add(new FieldViolation(nonBlank(fe.getField(), "request"), nonBlank(fe.getDefaultMessage(), "invalid value")));
        }
        if (violations.isEmpty()) {
            violations.add(new FieldViolation("request", "validation failed"));
        }
        return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_ERROR", "VALIDATION",
                "Validation failed", violations, req);
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ApiErrorResponse> handleMethodValidation(
            HandlerMethodValidationException ex, HttpServletRequest req) {
        List<FieldViolation> violations = new ArrayList<>();
        for (ParameterValidationResult result : ex.getParameterValidationResults()) {
            collectParameterViolations(result, violations);
        }
        if (violations.isEmpty()) {
            violations.add(new FieldViolation("parameter", "validation failed"));
        }
        return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_ERROR", "VALIDATION",
                "Validation failed", violations, req);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiErrorResponse> handleConstraintViolation(
            ConstraintViolationException ex, HttpServletRequest req) {
        List<FieldViolation> violations = new ArrayList<>();
        for (ConstraintViolation<?> v : ex.getConstraintViolations()) {
            violations.add(new FieldViolation(extractLeafNodeName(v.getPropertyPath()), nonBlank(v.getMessage(), "invalid value")));
        }
        return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_ERROR", "VALIDATION",
                "Validation failed", violations, req);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiErrorResponse> handleMessageNotReadable(
            HttpMessageNotReadableException ex, HttpServletRequest req) {
        UnrecognizedPropertyException unrecognized = findCause(ex, UnrecognizedPropertyException.class);
        if (unrecognized != null) {
            String field = nonBlank(unrecognized.getPropertyName(), "unknown");
            return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_ERROR", "VALIDATION",
                    "Unknown request property", List.of(new FieldViolation(field, "unknown property")), req);
        }
        MismatchedInputException mismatched = findCause(ex, MismatchedInputException.class);
        String fieldName = extractJsonFieldName(mismatched);
        if (fieldName != null) {
            return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_ERROR", "VALIDATION",
                    "Invalid field type or value", List.of(new FieldViolation(fieldName, "invalid value")), req);
        }
        return buildError(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "CONTRACT",
                "Malformed or missing JSON request body", List.of(), req);
    }

    @ExceptionHandler({
            MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class,
            HttpMediaTypeNotSupportedException.class
    })
    public ResponseEntity<ApiErrorResponse> handleBadContract(Exception ex, HttpServletRequest req) {
        return buildError(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "CONTRACT",
                "Invalid request parameter or media type", List.of(), req);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiErrorResponse> handleNoResource(NoResourceFoundException ex, HttpServletRequest req) {
        return buildError(HttpStatus.NOT_FOUND, "NOT_FOUND", "NOT_FOUND", "Resource not found", List.of(), req);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiErrorResponse> handleMethodNotAllowed(HttpRequestMethodNotSupportedException ex, HttpServletRequest req) {
        return buildError(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", "CONTRACT", "Method not allowed", List.of(), req);
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiErrorResponse> handleDataIntegrity(DataIntegrityViolationException ex, HttpServletRequest req) {
        SQLException sqlEx = findCause(ex, SQLException.class);
        String sqlState = sqlEx != null ? sqlEx.getSQLState() : null;
        if (SQLSTATE_UNIQUE_VIOLATION.equals(sqlState)) {
            String raw = sqlEx.getMessage() == null ? "" : sqlEx.getMessage().toLowerCase(Locale.ROOT);
            if (raw.contains("cost_centers") || raw.contains("uq_cost_centers_code")) {
                return buildError(HttpStatus.CONFLICT, "DUPLICATE_COST_CENTER", "DB_CONSTRAINT",
                        "Cost center code already exists", List.of(), req);
            }
            return buildError(HttpStatus.CONFLICT, "DUPLICATE_OPERATOR", "DB_CONSTRAINT",
                    "Operator email already exists", List.of(), req);
        }
        if (SQLSTATE_CHECK_VIOLATION_H2.equals(sqlState) || SQLSTATE_CHECK_VIOLATION_PG.equals(sqlState)) {
            return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "POLICY_CHECK_VIOLATION", "INVARIANT",
                    "Claim violates database policy constraint", List.of(), req);
        }
        log.error("Unhandled data integrity failure on {} [sqlState={}]", requestPath(req), sqlState);
        return buildError(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "INTERNAL",
                "Unexpected internal persistence error", List.of(), req);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiErrorResponse> handleUnexpected(Exception ex, HttpServletRequest req) {
        log.error("Unhandled internal exception on {} [type={}]", requestPath(req), ex.getClass().getName());
        return buildError(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "INTERNAL",
                "Unexpected internal error", List.of(), req);
    }

    private void collectParameterViolations(ParameterValidationResult result, List<FieldViolation> violations) {
        if (result instanceof ParameterErrors errors) {
            for (FieldError fe : errors.getFieldErrors()) {
                violations.add(new FieldViolation(nonBlank(fe.getField(), "parameter"), nonBlank(fe.getDefaultMessage(), "invalid value")));
            }
            return;
        }
        String param = resolveParameterName(result.getMethodParameter());
        for (MessageSourceResolvable error : result.getResolvableErrors()) {
            violations.add(new FieldViolation(param, nonBlank(error.getDefaultMessage(), "invalid value")));
        }
    }

    private String extractJsonFieldName(MismatchedInputException mismatched) {
        if (mismatched == null || mismatched.getPath() == null) {
            return null;
        }
        for (JacksonException.Reference ref : mismatched.getPath()) {
            if (ref.getPropertyName() != null && !ref.getPropertyName().isBlank()) {
                return ref.getPropertyName();
            }
        }
        return null;
    }

    private String resolveParameterName(MethodParameter parameter) {
        RequestParam rp = parameter.getParameterAnnotation(RequestParam.class);
        if (rp != null && !rp.name().isBlank()) return rp.name();
        if (rp != null && !rp.value().isBlank()) return rp.value();
        PathVariable pv = parameter.getParameterAnnotation(PathVariable.class);
        if (pv != null && !pv.name().isBlank()) return pv.name();
        if (pv != null && !pv.value().isBlank()) return pv.value();
        return nonBlank(parameter.getParameterName(), "parameter");
    }

    private String extractLeafNodeName(Path propertyPath) {
        String leaf = null;
        for (Path.Node node : propertyPath) {
            if (node.getName() != null && !node.getName().isBlank()) {
                leaf = node.getName();
            }
        }
        return nonBlank(leaf, "parameter");
    }

    private <T extends Throwable> T findCause(Throwable root, Class<T> type) {
        Throwable cur = root;
        for (int i = 0; i < 16 && cur != null; i++) {
            if (type.isInstance(cur)) {
                return type.cast(cur);
            }
            cur = cur.getCause();
        }
        return null;
    }

    private ResponseEntity<ApiErrorResponse> buildError(
            HttpStatus status, String code, String category, String message,
            List<FieldViolation> fieldErrors, HttpServletRequest req) {
        return ResponseEntity.status(status).body(new ApiErrorResponse(
                code, category, message, fieldErrors, Instant.now(), requestPath(req)));
    }

    private String requestPath(HttpServletRequest req) {
        String uri = req.getRequestURI();
        return (uri == null || uri.isBlank()) ? "/" : uri;
    }

    private String nonBlank(String v, String fallback) {
        return (v == null || v.isBlank()) ? fallback : v;
    }
}
