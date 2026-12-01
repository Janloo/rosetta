package dev.rosetta.runtime.port.mem;

import dev.rosetta.runtime.port.HashPort;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Deterministic SHA-256 hex digest provider ({@code JvmSha256} / {@code PureSha256}).
 */
public final class JvmSha256Port implements HashPort {

    public static final JvmSha256Port INSTANCE = new JvmSha256Port();
    private static final HexFormat HEX = HexFormat.of();

    @Override
    public String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data == null ? new byte[0] : data);
            return HEX.formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable in JVM", ex);
        }
    }
}
