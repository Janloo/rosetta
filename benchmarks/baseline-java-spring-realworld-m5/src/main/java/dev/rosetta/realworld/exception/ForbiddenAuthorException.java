package dev.rosetta.realworld.exception;

public class ForbiddenAuthorException extends RuntimeException {

    public ForbiddenAuthorException(String slug) {
        super("Only the article author may perform this operation: " + slug);
    }
}
