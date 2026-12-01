package dev.rosetta.bench01.exception;

public class InvalidExportFormatException extends RuntimeException {

    private final String format;

    public InvalidExportFormatException(String format) {
        super("Unsupported export format: " + format);
        this.format = format;
    }

    public String getFormat() {
        return format;
    }
}
