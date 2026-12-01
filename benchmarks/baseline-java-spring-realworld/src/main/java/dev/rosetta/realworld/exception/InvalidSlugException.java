package dev.rosetta.realworld.exception;

public class InvalidSlugException extends RuntimeException {

    private final String field;

    public InvalidSlugException(String field, String message) {
        super(message);
        this.field = field;
    }

    public String getField() {
        return field;
    }
}
