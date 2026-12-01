package dev.rosetta.bench01.exception;

import java.util.UUID;

public class RecordNotFoundException extends RuntimeException {

    public RecordNotFoundException(UUID id) {
        super("Record not found: " + id);
    }
}
