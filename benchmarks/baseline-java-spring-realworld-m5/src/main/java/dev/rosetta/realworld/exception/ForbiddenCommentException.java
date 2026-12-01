package dev.rosetta.realworld.exception;

import java.util.UUID;

public class ForbiddenCommentException extends RuntimeException {

    public ForbiddenCommentException(UUID commentId) {
        super("Only the comment author may delete this comment: " + commentId);
    }
}
