package dev.rosetta.bench01.exception;

import dev.rosetta.bench01.domain.Currency;
import dev.rosetta.bench01.domain.RecordStatus;
import dev.rosetta.bench01.dto.ApiErrorResponse;
import dev.rosetta.bench01.dto.ErrorCategory;
import dev.rosetta.bench01.dto.ExportFormat;
import dev.rosetta.bench01.dto.FieldViolation;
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
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.exc.UnrecognizedPropertyException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private static final String SQLSTATE_UNIQUE_VIOLATION = "23505";

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiErrorResponse> handleMethodArgumentNotValid(
            MethodArgumentNotValidException ex,
            HttpServletRequest request
    ) {
        List<FieldViolation> violations = new ArrayList<>();
        for (FieldError fieldError : ex.getBindingResult().getFieldErrors()) {
            String msg = nonBlank(fieldError.getDefaultMessage(), "invalid value");
            violations.add(new FieldViolation(nonBlank(fieldError.getField(), "request"), msg));
        }
        ex.getBindingResult().getGlobalErrors().forEach(err ->
                violations.add(new FieldViolation("request", nonBlank(err.getDefaultMessage(), "invalid request")))
        );
        if (violations.isEmpty()) {
            violations.add(new FieldViolation("request", "validation failed"));
        }
        return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_ERROR", ErrorCategory.VALIDATION,
                "Request validation failed", violations, request);
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ApiErrorResponse> handleMethodValidation(
            HandlerMethodValidationException ex,
            HttpServletRequest request
    ) {
        List<FieldViolation> violations = new ArrayList<>();
        for (ParameterValidationResult result : ex.getParameterValidationResults()) {
            collectParameterViolations(result, violations);
        }
        if (violations.isEmpty()) {
            violations.add(new FieldViolation("parameter", "validation failed"));
        }
        return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_ERROR", ErrorCategory.VALIDATION,
                "Request parameter validation failed", violations, request);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiErrorResponse> handleConstraintViolation(
            ConstraintViolationException ex,
            HttpServletRequest request
    ) {
        List<FieldViolation> violations = new ArrayList<>();
        for (ConstraintViolation<?> violation : ex.getConstraintViolations()) {
            String field = extractLeafNodeName(violation.getPropertyPath());
            violations.add(new FieldViolation(field, nonBlank(violation.getMessage(), "invalid value")));
        }
        if (violations.isEmpty()) {
            violations.add(new FieldViolation("parameter", "validation failed"));
        }
        return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_ERROR", ErrorCategory.VALIDATION,
                "Constraint validation failed", violations, request);
    }

    @ExceptionHandler(InvalidExportFormatException.class)
    public ResponseEntity<ApiErrorResponse> handleInvalidExportFormat(
            InvalidExportFormatException ex,
            HttpServletRequest request
    ) {
        List<FieldViolation> violations = List.of(
                new FieldViolation("format", "unsupported export format")
        );
        return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_ERROR", ErrorCategory.VALIDATION,
                "Unsupported export format", violations, request);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiErrorResponse> handleMessageNotReadable(
            HttpMessageNotReadableException ex,
            HttpServletRequest request
    ) {
        UnrecognizedPropertyException unrecognized = findCause(ex, UnrecognizedPropertyException.class);
        if (unrecognized != null) {
            String prop = nonBlank(unrecognized.getPropertyName(), "unknown");
            return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_ERROR", ErrorCategory.VALIDATION,
                    "Unknown request property", List.of(new FieldViolation(prop, "unknown property is not allowed")), request);
        }

        MismatchedInputException mismatched = findCause(ex, MismatchedInputException.class);
        if (mismatched != null) {
            ResponseEntity<ApiErrorResponse> enumError = resolveEnumMismatchError(mismatched, request);
            if (enumError != null) {
                return enumError;
            }
        }

        return buildError(HttpStatus.BAD_REQUEST, "BAD_REQUEST", ErrorCategory.CONTRACT,
                "Malformed or unreadable JSON request body", List.of(), request);
    }

    private ResponseEntity<ApiErrorResponse> resolveEnumMismatchError(
            MismatchedInputException mismatched,
            HttpServletRequest request
    ) {
        Class<?> targetType = mismatched.getTargetType();
        if (ExportFormat.class.equals(targetType)) {
            return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_ERROR", ErrorCategory.VALIDATION,
                    "Unsupported export format", List.of(new FieldViolation("format", "unsupported export format")), request);
        }
        if (Currency.class.equals(targetType)) {
            return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_ERROR", ErrorCategory.VALIDATION,
                    "Request validation failed", List.of(new FieldViolation("currency", "must be one of EUR, USD, GBP")), request);
        }
        if (RecordStatus.class.equals(targetType)) {
            return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_ERROR", ErrorCategory.VALIDATION,
                    "Request validation failed", List.of(new FieldViolation("status", "must be one of DRAFT, ACTIVE, ARCHIVED")), request);
        }
        return null;
    }

    @ExceptionHandler({
            MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class,
            HttpMediaTypeNotSupportedException.class
    })
    public ResponseEntity<ApiErrorResponse> handleBadContractRequest(
            Exception ex,
            HttpServletRequest request
    ) {
        return buildError(HttpStatus.BAD_REQUEST, "BAD_REQUEST", ErrorCategory.CONTRACT,
                "Invalid request parameter or media type", List.of(), request);
    }

    @ExceptionHandler(RecordNotFoundException.class)
    public ResponseEntity<ApiErrorResponse> handleNotFound(
            RecordNotFoundException ex,
            HttpServletRequest request
    ) {
        return buildError(HttpStatus.NOT_FOUND, "RECORD_NOT_FOUND", ErrorCategory.NOT_FOUND,
                "Requested record was not found", List.of(), request);
    }

    @ExceptionHandler(DuplicateRecordCodeException.class)
    public ResponseEntity<ApiErrorResponse> handleDuplicateCode(
            DuplicateRecordCodeException ex,
            HttpServletRequest request
    ) {
        return buildError(HttpStatus.CONFLICT, "DUPLICATE_CODE", ErrorCategory.DB_CONSTRAINT,
                "Record code already exists", List.of(), request);
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiErrorResponse> handleDataIntegrity(
            DataIntegrityViolationException ex,
            HttpServletRequest request
    ) {
        if (isDuplicateCodeConstraint(ex)) {
            return buildError(HttpStatus.CONFLICT, "DUPLICATE_CODE", ErrorCategory.DB_CONSTRAINT,
                    "Record code already exists", List.of(), request);
        }
        log.error("Unhandled data integrity failure on {}", requestPath(request), ex);
        return buildError(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", ErrorCategory.INTERNAL,
                "Unexpected internal persistence error", List.of(), request);
    }

    @ExceptionHandler(ArchivedRecordImmutableException.class)
    public ResponseEntity<ApiErrorResponse> handleArchivedRecordImmutable(
            ArchivedRecordImmutableException ex,
            HttpServletRequest request
    ) {
        return buildError(HttpStatus.CONFLICT, "ARCHIVED_RECORD_IMMUTABLE", ErrorCategory.INVARIANT,
                "Archived record cannot be modified", List.of(), request);
    }

    @ExceptionHandler({
            OptimisticLockConflictException.class,
            ObjectOptimisticLockingFailureException.class,
            OptimisticLockException.class
    })
    public ResponseEntity<ApiErrorResponse> handleOptimisticLock(
            Exception ex,
            HttpServletRequest request
    ) {
        return buildError(HttpStatus.CONFLICT, "OPTIMISTIC_LOCK_CONFLICT", ErrorCategory.CONCURRENCY,
                "Record version conflict detected", List.of(), request);
    }

    @ExceptionHandler(ExportIoException.class)
    public ResponseEntity<ApiErrorResponse> handleExportIo(
            ExportIoException ex,
            HttpServletRequest request
    ) {
        log.error("Filesystem export I/O failure on {}", requestPath(request), ex);
        return buildError(HttpStatus.SERVICE_UNAVAILABLE, "EXPORT_IO_FAILURE", ErrorCategory.FS_IO,
                "Atomic record export failed due to filesystem I/O error", List.of(), request);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiErrorResponse> handleUnexpected(
            Exception ex,
            HttpServletRequest request
    ) {
        log.error("Unhandled internal exception on {}", requestPath(request), ex);
        return buildError(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", ErrorCategory.INTERNAL,
                "Unexpected internal error", List.of(), request);
    }

    private void collectParameterViolations(ParameterValidationResult result, List<FieldViolation> out) {
        if (result instanceof ParameterErrors errors) {
            for (FieldError fe : errors.getFieldErrors()) {
                out.add(new FieldViolation(nonBlank(fe.getField(), "parameter"), nonBlank(fe.getDefaultMessage(), "invalid value")));
            }
            return;
        }
        String paramName = resolveParameterName(result.getMethodParameter());
        for (MessageSourceResolvable error : result.getResolvableErrors()) {
            out.add(new FieldViolation(paramName, nonBlank(error.getDefaultMessage(), "invalid value")));
        }
    }

    private String resolveParameterName(MethodParameter parameter) {
        RequestParam reqParam = parameter.getParameterAnnotation(RequestParam.class);
        if (reqParam != null) {
            if (!reqParam.name().isBlank()) {
                return reqParam.name();
            }
            if (!reqParam.value().isBlank()) {
                return reqParam.value();
            }
        }
        PathVariable pathVar = parameter.getParameterAnnotation(PathVariable.class);
        if (pathVar != null) {
            if (!pathVar.name().isBlank()) {
                return pathVar.name();
            }
            if (!pathVar.value().isBlank()) {
                return pathVar.value();
            }
        }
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

    private boolean isDuplicateCodeConstraint(Throwable root) {
        SQLException sqlEx = findCause(root, SQLException.class);
        while (sqlEx != null) {
            if (SQLSTATE_UNIQUE_VIOLATION.equals(sqlEx.getSQLState())) {
                return true;
            }
            String msg = sqlEx.getMessage();
            if (msg != null && msg.toLowerCase(Locale.ROOT).contains("uq_records_code")) {
                return true;
            }
            sqlEx = sqlEx.getNextException();
        }
        return false;
    }

    private <T extends Throwable> T findCause(Throwable root, Class<T> targetType) {
        Throwable current = root;
        for (int depth = 0; depth < 16 && current != null; depth += 1) {
            if (targetType.isInstance(current)) {
                return targetType.cast(current);
            }
            current = current.getCause();
        }
        return null;
    }

    private ResponseEntity<ApiErrorResponse> buildError(
            HttpStatus status,
            String code,
            ErrorCategory category,
            String message,
            List<FieldViolation> fieldErrors,
            HttpServletRequest request
    ) {
        ApiErrorResponse body = new ApiErrorResponse(
                code,
                category,
                message,
                fieldErrors,
                Instant.now(),
                requestPath(request)
        );
        return ResponseEntity.status(status).body(body);
    }

    private String requestPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return (uri == null || uri.isBlank()) ? "/" : uri;
    }

    private String nonBlank(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value;
    }
}
