package dev.rosetta.realworld.exception;

public class InvalidExportFormatException extends RuntimeException {

    public InvalidExportFormatException(String format) {
        super("Unsupported export format: " + format);
    }
}
