package dev.rosetta.bench01.exception;

import java.util.UUID;

public class OptimisticLockConflictException extends RuntimeException {

    public OptimisticLockConflictException(UUID id, Integer expectedVersion, Integer currentVersion) {
        super("Optimistic lock conflict for record " + id
                + ": expected version " + expectedVersion
                + " but current version is " + currentVersion);
    }
}
