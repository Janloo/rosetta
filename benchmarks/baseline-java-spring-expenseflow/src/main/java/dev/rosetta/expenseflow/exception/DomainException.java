package dev.rosetta.expenseflow.exception;

import java.util.Objects;
import org.springframework.http.HttpStatus;

public class DomainException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final String category;

    public DomainException(HttpStatus status, String code, String category, String message) {
        super(message);
        this.status = Objects.requireNonNull(status, "status must not be null");
        this.code = Objects.requireNonNull(code, "code must not be null");
        this.category = Objects.requireNonNull(category, "category must not be null");
    }

    public DomainException(HttpStatus status, String code, String category, String message, Throwable cause) {
        super(message, cause);
        this.status = Objects.requireNonNull(status, "status must not be null");
        this.code = Objects.requireNonNull(code, "code must not be null");
        this.category = Objects.requireNonNull(category, "category must not be null");
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }

    public String getCategory() {
        return category;
    }
}
