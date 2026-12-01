package dev.rosetta.runtime.port.fs;

import dev.rosetta.runtime.core.Outcome;

import java.nio.charset.StandardCharsets;

/**
 * Capability port for confined, crash-safe atomic filesystem writes.
 */
public interface FsPort {

    Outcome<FsWriteResult> writeAtomic(String fileName, byte[] data);

    default Outcome<FsWriteResult> writeAtomicUtf8(String fileName, String content) {
        byte[] bytes = content == null ? new byte[0] : content.getBytes(StandardCharsets.UTF_8);
        return writeAtomic(fileName, bytes);
    }
}
