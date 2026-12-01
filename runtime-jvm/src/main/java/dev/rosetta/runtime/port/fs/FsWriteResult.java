package dev.rosetta.runtime.port.fs;

import java.util.Objects;

/**
 * Result of an atomic file export write operation.
 */
public record FsWriteResult(String fileName, int bytesWritten) {
    public FsWriteResult {
        Objects.requireNonNull(fileName, "fileName must not be null");
        if (fileName.isBlank()) {
            throw new IllegalArgumentException("fileName must not be blank");
        }
        if (bytesWritten < 0) {
            throw new IllegalArgumentException("bytesWritten must be >= 0");
        }
    }
}
