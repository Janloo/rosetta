package dev.rosetta.runtime.core;

import java.util.Objects;

/**
 * Structured field-level contract/refinement violation with machine-readable error code.
 */
public record FieldViolation(String field, String code, String message) {
    public FieldViolation {
        Objects.requireNonNull(field, "field must not be null");
        Objects.requireNonNull(message, "message must not be null");
        if (field.isBlank()) {
            throw new IllegalArgumentException("field must not be blank");
        }
        if (code == null || code.isBlank()) {
            code = "INVALID";
        }
        if (message.isBlank()) {
            throw new IllegalArgumentException("message must not be blank");
        }
    }

    public FieldViolation(String field, String message) {
        this(field, "INVALID", message);
    }
}
