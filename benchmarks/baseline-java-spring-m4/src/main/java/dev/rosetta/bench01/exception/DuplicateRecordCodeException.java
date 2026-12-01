package dev.rosetta.bench01.exception;

public class DuplicateRecordCodeException extends RuntimeException {

    public DuplicateRecordCodeException(String code) {
        super("Record code already exists: " + code);
    }
}
