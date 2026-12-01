package dev.rosetta.runtime.port;

import dev.rosetta.runtime.port.mem.JvmSha256Port;

import java.nio.charset.StandardCharsets;

/**
 * Cryptographic hashing capability port ({@code JvmSha256} / {@code PureSha256}).
 */
@FunctionalInterface
public interface HashPort {

    String sha256Hex(byte[] data);

    default String sha256HexUtf8(String text) {
        return sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    static HashPort sha256() {
        return JvmSha256Port.INSTANCE;
    }
}
