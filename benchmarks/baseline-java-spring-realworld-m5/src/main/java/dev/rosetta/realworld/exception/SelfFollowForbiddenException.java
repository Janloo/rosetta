package dev.rosetta.realworld.exception;

public class SelfFollowForbiddenException extends RuntimeException {

    public SelfFollowForbiddenException() {
        super("Users cannot follow themselves");
    }
}
