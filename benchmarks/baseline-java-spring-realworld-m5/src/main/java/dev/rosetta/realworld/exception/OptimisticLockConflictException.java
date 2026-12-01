package dev.rosetta.realworld.exception;

public class OptimisticLockConflictException extends RuntimeException {

    public OptimisticLockConflictException(String slug, int expectedVersion, int actualVersion) {
        super("Version conflict for article " + slug + ": expected " + expectedVersion + ", actual " + actualVersion);
    }
}
