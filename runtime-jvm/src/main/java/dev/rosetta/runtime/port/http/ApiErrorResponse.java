package dev.rosetta.runtime.port.http;

import dev.rosetta.runtime.core.FieldViolation;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Sanitized Channel-A HTTP error envelope matching {@code ApiErrorResponse}
 * in {@code bench-01-openapi.yaml} ({@code mustNotLeakStackTrace: true}).
 */
public record ApiErrorResponse(
        String code,
        String category,
        String message,
        List<FieldViolation> fieldErrors,
        Instant timestamp,
        String path
) {
    public ApiErrorResponse {
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(category, "category");
        Objects.requireNonNull(message, "message");
        Objects.requireNonNull(timestamp, "timestamp");
        fieldErrors = fieldErrors == null ? List.of() : List.copyOf(fieldErrors);
        path = (path == null || path.isBlank()) ? "/" : path;
    }
}
