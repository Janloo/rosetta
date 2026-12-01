package dev.rosetta.runtime.port.auth;

import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.port.ClockPort;
import dev.rosetta.runtime.port.mem.FixedClockPort;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * Pure deterministic {@link AuthPort} ({@code PureAuth()}) for container-free {@code TestPure}
 * suites executing in {@code < 1 ms} with deterministic salted SHA-256 password hashes and
 * {@link ClockPort}-based {@code HS256} JWTs.
 */
public final class PureAuthPort implements AuthPort {

    public static final long DEFAULT_TTL_SECONDS = 86_400L;

    private static final byte[] DEFAULT_PURE_SECRET =
            "rosetta-pure-test-auth-secret-2026".getBytes(StandardCharsets.UTF_8);
    private static final HexFormat HEX = HexFormat.of();

    private final ClockPort clock;
    private final byte[] jwtSecret;
    private final long ttlSeconds;

    public PureAuthPort() {
        this(FixedClockPort.utc2026());
    }

    public PureAuthPort(ClockPort clock) {
        this(clock, DEFAULT_PURE_SECRET, DEFAULT_TTL_SECONDS);
    }

    public PureAuthPort(ClockPort clock, byte[] jwtSecret, long ttlSeconds) {
        this.clock = Objects.requireNonNull(clock, "clock");
        Objects.requireNonNull(jwtSecret, "jwtSecret");
        if (jwtSecret.length == 0) {
            throw new IllegalArgumentException("jwtSecret must not be empty");
        }
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("ttlSeconds must be > 0");
        }
        this.jwtSecret = jwtSecret.clone();
        this.ttlSeconds = ttlSeconds;
    }

    @Override
    public String hashPassword(String raw) {
        Objects.requireNonNull(raw, "raw");
        byte[] saltFull = sha256(("rosetta-pure-salt:" + raw).getBytes(StandardCharsets.UTF_8));
        String saltHex = HEX.formatHex(saltFull, 0, 16);
        byte[] digest = sha256((saltHex + ":" + raw).getBytes(StandardCharsets.UTF_8));
        return "pure-sha256$" + saltHex + "$" + HEX.formatHex(digest);
    }

    @Override
    public boolean verifyPassword(String raw, String hash) {
        if (raw == null || hash == null) {
            return false;
        }
        String[] parts = hash.split("\\$", -1);
        if (parts.length != 3 || !"pure-sha256".equals(parts[0]) || parts[1].isEmpty() || parts[2].isEmpty()) {
            return false;
        }
        try {
            byte[] expected = HEX.parseHex(parts[2]);
            byte[] actual = sha256((parts[1] + ":" + raw).getBytes(StandardCharsets.UTF_8));
            return MessageDigest.isEqual(expected, actual);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    @Override
    public String issueToken(UUID userId) {
        Objects.requireNonNull(userId, "userId");
        return HmacJwtCodec.issue(userId, clock, jwtSecret, ttlSeconds);
    }

    @Override
    public Outcome<UUID> verifyToken(String token) {
        return HmacJwtCodec.verify(token, clock, jwtSecret);
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 not available", ex);
        }
    }
}
