package dev.rosetta.runtime.port.auth;

import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.port.ClockPort;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.spec.InvalidKeySpecException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * Production {@link AuthPort} ({@code JwtAuth()}) using {@code PBKDF2WithHmacSHA256}
 * (CSPRNG 16-byte salt, 65536 iterations) and standard {@code HS256} JWTs keyed from
 * {@code ROSETTA_JWT_SECRET} (or an ephemeral CSPRNG secret if unset).
 */
public final class JwtAuthPort implements AuthPort {

    public static final String ENV_JWT_SECRET = "ROSETTA_JWT_SECRET";
    public static final long DEFAULT_TTL_SECONDS = 86_400L;

    private static final String PBKDF2_ALGO = "PBKDF2WithHmacSHA256";
    private static final int SALT_BYTES = 16;
    private static final int PBKDF2_ITERATIONS = 65_536;
    private static final int PBKDF2_KEY_BITS = 256;
    private static final HexFormat HEX = HexFormat.of();
    private static final SecureRandom CSPRNG = new SecureRandom();
    private static final byte[] EPHEMERAL_FALLBACK_SECRET = generateEphemeralSecret();

    private final ClockPort clock;
    private final byte[] jwtSecret;
    private final long ttlSeconds;

    public JwtAuthPort() {
        this(ClockPort.system());
    }

    public JwtAuthPort(ClockPort clock) {
        this(clock, resolveSecretFromEnv(), DEFAULT_TTL_SECONDS);
    }

    public JwtAuthPort(ClockPort clock, byte[] jwtSecret, long ttlSeconds) {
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

    private static byte[] generateEphemeralSecret() {
        byte[] key = new byte[32];
        CSPRNG.nextBytes(key);
        return key;
    }

    private static byte[] resolveSecretFromEnv() {
        String env = System.getenv(ENV_JWT_SECRET);
        if (env == null || env.isBlank()) {
            return EPHEMERAL_FALLBACK_SECRET;
        }
        return env.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public String hashPassword(String raw) {
        Objects.requireNonNull(raw, "raw");
        byte[] salt = new byte[SALT_BYTES];
        CSPRNG.nextBytes(salt);
        byte[] derived = pbkdf2(raw.toCharArray(), salt, PBKDF2_KEY_BITS);
        return "pbkdf2$" + HEX.formatHex(salt) + "$" + HEX.formatHex(derived);
    }

    @Override
    public boolean verifyPassword(String raw, String hash) {
        if (raw == null || hash == null) {
            return false;
        }
        String[] parts = hash.split("\\$", -1);
        if (parts.length != 3 || !"pbkdf2".equals(parts[0]) || parts[1].isEmpty() || parts[2].isEmpty()) {
            return false;
        }
        try {
            byte[] salt = HEX.parseHex(parts[1]);
            byte[] expected = HEX.parseHex(parts[2]);
            byte[] actual = pbkdf2(raw.toCharArray(), salt, expected.length * 8);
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

    private static byte[] pbkdf2(char[] password, byte[] salt, int keyBits) {
        PBEKeySpec spec = new PBEKeySpec(password, salt, PBKDF2_ITERATIONS, keyBits);
        try {
            SecretKeyFactory factory = SecretKeyFactory.getInstance(PBKDF2_ALGO);
            return factory.generateSecret(spec).getEncoded();
        } catch (NoSuchAlgorithmException | InvalidKeySpecException ex) {
            throw new IllegalStateException("Failed computing PBKDF2WithHmacSHA256", ex);
        } finally {
            spec.clearPassword();
        }
    }
}
