package dev.rosetta.realworld.exception;

import dev.rosetta.realworld.dto.ApiErrorResponse;
import dev.rosetta.realworld.dto.ErrorCategory;
import dev.rosetta.realworld.dto.ExportFormat;
import dev.rosetta.realworld.dto.FieldViolation;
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

    @ExceptionHandler(UnauthorizedException.class)
    public ResponseEntity<ApiErrorResponse> handleUnauthorized(UnauthorizedException ex, HttpServletRequest req) {
        return buildError(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", ErrorCategory.SECURITY,
                "Authentication required", List.of(), req);
    }

    @ExceptionHandler(InvalidCredentialsException.class)
    public ResponseEntity<ApiErrorResponse> handleInvalidCredentials(InvalidCredentialsException ex, HttpServletRequest req) {
        return buildError(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", ErrorCategory.SECURITY,
                "Invalid email or password", List.of(), req);
    }

    @ExceptionHandler(ForbiddenAuthorException.class)
    public ResponseEntity<ApiErrorResponse> handleForbiddenAuthor(ForbiddenAuthorException ex, HttpServletRequest req) {
        return buildError(HttpStatus.FORBIDDEN, "FORBIDDEN_AUTHOR", ErrorCategory.SECURITY,
                "Only the author can modify this article", List.of(), req);
    }

    @ExceptionHandler(ForbiddenCommentException.class)
    public ResponseEntity<ApiErrorResponse> handleForbiddenComment(ForbiddenCommentException ex, HttpServletRequest req) {
        return buildError(HttpStatus.FORBIDDEN, "FORBIDDEN_COMMENT", ErrorCategory.SECURITY,
                "Only the comment author can delete it", List.of(), req);
    }

    @ExceptionHandler(ProfileNotFoundException.class)
    public ResponseEntity<ApiErrorResponse> handleProfileNotFound(ProfileNotFoundException ex, HttpServletRequest req) {
        return buildError(HttpStatus.NOT_FOUND, "PROFILE_NOT_FOUND", ErrorCategory.NOT_FOUND,
                "Profile not found", List.of(), req);
    }

    @ExceptionHandler(ArticleNotFoundException.class)
    public ResponseEntity<ApiErrorResponse> handleArticleNotFound(ArticleNotFoundException ex, HttpServletRequest req) {
        return buildError(HttpStatus.NOT_FOUND, "ARTICLE_NOT_FOUND", ErrorCategory.NOT_FOUND,
                "Article not found", List.of(), req);
    }

    @ExceptionHandler(CommentNotFoundException.class)
    public ResponseEntity<ApiErrorResponse> handleCommentNotFound(CommentNotFoundException ex, HttpServletRequest req) {
        return buildError(HttpStatus.NOT_FOUND, "COMMENT_NOT_FOUND", ErrorCategory.NOT_FOUND,
                "Comment not found", List.of(), req);
    }

    @ExceptionHandler(DuplicateUserException.class)
    public ResponseEntity<ApiErrorResponse> handleDuplicateUser(DuplicateUserException ex, HttpServletRequest req) {
        return buildError(HttpStatus.CONFLICT, "DUPLICATE_USER", ErrorCategory.DB_CONSTRAINT,
                "Email or username already exists", List.of(), req);
    }

    @ExceptionHandler(DuplicateSlugException.class)
    public ResponseEntity<ApiErrorResponse> handleDuplicateSlug(DuplicateSlugException ex, HttpServletRequest req) {
        return buildError(HttpStatus.CONFLICT, "DUPLICATE_SLUG", ErrorCategory.DB_CONSTRAINT,
                "Article slug already exists", List.of(), req);
    }

    @ExceptionHandler(SelfFollowForbiddenException.class)
    public ResponseEntity<ApiErrorResponse> handleSelfFollow(SelfFollowForbiddenException ex, HttpServletRequest req) {
        return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "SELF_FOLLOW_FORBIDDEN", ErrorCategory.INVARIANT,
                "Cannot follow yourself", List.of(), req);
    }

    @ExceptionHandler(ArticleLockedException.class)
    public ResponseEntity<ApiErrorResponse> handleArticleLocked(ArticleLockedException ex, HttpServletRequest req) {
        return buildError(HttpStatus.CONFLICT, "ARTICLE_LOCKED", ErrorCategory.INVARIANT,
                "Article is locked", List.of(), req);
    }

    @ExceptionHandler({
            OptimisticLockConflictException.class,
            ObjectOptimisticLockingFailureException.class,
            OptimisticLockException.class
    })
    public ResponseEntity<ApiErrorResponse> handleOptimisticLock(Exception ex, HttpServletRequest req) {
        return buildError(HttpStatus.CONFLICT, "OPTIMISTIC_LOCK_CONFLICT", ErrorCategory.CONCURRENCY,
                "Optimistic lock conflict", List.of(), req);
    }

    @ExceptionHandler(InvalidExportFormatException.class)
    public ResponseEntity<ApiErrorResponse> handleInvalidExportFormat(InvalidExportFormatException ex, HttpServletRequest req) {
        return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_ERROR", ErrorCategory.VALIDATION,
                "Unsupported export format", List.of(new FieldViolation("format", "unsupported export format")), req);
    }

    @ExceptionHandler(InvalidSlugException.class)
    public ResponseEntity<ApiErrorResponse> handleInvalidSlug(InvalidSlugException ex, HttpServletRequest req) {
        return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_ERROR", ErrorCategory.VALIDATION,
                "Validation failed", List.of(new FieldViolation("title", "invalid slug input")), req);
    }

    @ExceptionHandler(ExportIoException.class)
    public ResponseEntity<ApiErrorResponse> handleExportIo(ExportIoException ex, HttpServletRequest req) {
        log.error("Filesystem export I/O failure on {}", requestPath(req), ex);
        return buildError(HttpStatus.SERVICE_UNAVAILABLE, "EXPORT_IO_FAILURE", ErrorCategory.FS_IO,
                "Failed exporting article file", List.of(), req);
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
        return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_ERROR", ErrorCategory.VALIDATION,
                "Validation failed", violations, req);
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ApiErrorResponse> handleMethodValidation(
            HandlerMethodValidationException ex, HttpServletRequest req) {
        List<FieldViolation> violations = new ArrayList<>();
        for (ParameterValidationResult result : ex.getParameterValidationResults()) {
            if (result instanceof ParameterErrors errors) {
                for (FieldError fe : errors.getFieldErrors()) {
                    violations.add(new FieldViolation(nonBlank(fe.getField(), "parameter"), nonBlank(fe.getDefaultMessage(), "invalid value")));
                }
            } else {
                String param = resolveParameterName(result.getMethodParameter());
                for (MessageSourceResolvable error : result.getResolvableErrors()) {
                    violations.add(new FieldViolation(param, nonBlank(error.getDefaultMessage(), "invalid value")));
                }
            }
        }
        if (violations.isEmpty()) {
            violations.add(new FieldViolation("parameter", "validation failed"));
        }
        return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_ERROR", ErrorCategory.VALIDATION,
                "Validation failed", violations, req);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiErrorResponse> handleConstraintViolation(
            ConstraintViolationException ex, HttpServletRequest req) {
        List<FieldViolation> violations = new ArrayList<>();
        for (ConstraintViolation<?> v : ex.getConstraintViolations()) {
            violations.add(new FieldViolation(extractLeafNodeName(v.getPropertyPath()), nonBlank(v.getMessage(), "invalid value")));
        }
        return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_ERROR", ErrorCategory.VALIDATION,
                "Validation failed", violations, req);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiErrorResponse> handleMessageNotReadable(
            HttpMessageNotReadableException ex, HttpServletRequest req) {
        UnrecognizedPropertyException unrecognized = findCause(ex, UnrecognizedPropertyException.class);
        if (unrecognized != null) {
            return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_ERROR", ErrorCategory.VALIDATION,
                    "Unknown request property", List.of(new FieldViolation(nonBlank(unrecognized.getPropertyName(), "unknown"), "unknown property")), req);
        }
        MismatchedInputException mismatched = findCause(ex, MismatchedInputException.class);
        if (mismatched != null && ExportFormat.class.equals(mismatched.getTargetType())) {
            return buildError(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_ERROR", ErrorCategory.VALIDATION,
                    "Unsupported export format", List.of(new FieldViolation("format", "unsupported export format")), req);
        }
        return buildError(HttpStatus.BAD_REQUEST, "BAD_REQUEST", ErrorCategory.CONTRACT,
                "Malformed JSON request body", List.of(), req);
    }

    @ExceptionHandler({
            MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class,
            HttpMediaTypeNotSupportedException.class
    })
    public ResponseEntity<ApiErrorResponse> handleBadContract(Exception ex, HttpServletRequest req) {
        return buildError(HttpStatus.BAD_REQUEST, "BAD_REQUEST", ErrorCategory.CONTRACT,
                "Invalid request parameter or media type", List.of(), req);
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiErrorResponse> handleDataIntegrity(DataIntegrityViolationException ex, HttpServletRequest req) {
        SQLException sqlEx = findCause(ex, SQLException.class);
        while (sqlEx != null) {
            if (SQLSTATE_UNIQUE_VIOLATION.equals(sqlEx.getSQLState())) {
                String msg = sqlEx.getMessage() == null ? "" : sqlEx.getMessage().toLowerCase(Locale.ROOT);
                if (msg.contains("slug")) {
                    return buildError(HttpStatus.CONFLICT, "DUPLICATE_SLUG", ErrorCategory.DB_CONSTRAINT,
                            "Article slug already exists", List.of(), req);
                }
                return buildError(HttpStatus.CONFLICT, "DUPLICATE_USER", ErrorCategory.DB_CONSTRAINT,
                        "Email or username already exists", List.of(), req);
            }
            sqlEx = sqlEx.getNextException();
        }
        log.error("Unhandled data integrity failure on {}", requestPath(req), ex);
        return buildError(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", ErrorCategory.INTERNAL,
                "Unexpected internal persistence error", List.of(), req);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiErrorResponse> handleUnexpected(Exception ex, HttpServletRequest req) {
        log.error("Unhandled internal exception on {}", requestPath(req), ex);
        return buildError(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", ErrorCategory.INTERNAL,
                "Unexpected internal error", List.of(), req);
    }

    private String resolveParameterName(MethodParameter parameter) {
        RequestParam rp = parameter.getParameterAnnotation(RequestParam.class);
        if (rp != null && !rp.name().isBlank()) return rp.name();
        PathVariable pv = parameter.getParameterAnnotation(PathVariable.class);
        if (pv != null && !pv.name().isBlank()) return pv.name();
        return nonBlank(parameter.getParameterName(), "parameter");
    }

    private String extractLeafNodeName(Path propertyPath) {
        String leaf = null;
        for (Path.Node node : propertyPath) {
            if (node.getName() != null && !node.getName().isBlank()) leaf = node.getName();
        }
        return nonBlank(leaf, "parameter");
    }

    private <T extends Throwable> T findCause(Throwable root, Class<T> type) {
        Throwable cur = root;
        for (int i = 0; i < 16 && cur != null; i++) {
            if (type.isInstance(cur)) return type.cast(cur);
            cur = cur.getCause();
        }
        return null;
    }

    private ResponseEntity<ApiErrorResponse> buildError(
            HttpStatus status, String code, ErrorCategory category, String message,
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
