package dev.rosetta.bench01.exception;

import java.util.UUID;

public class ArchivedRecordImmutableException extends RuntimeException {

    public ArchivedRecordImmutableException(UUID id) {
        super("Archived record cannot be modified: " + id);
    }
}
