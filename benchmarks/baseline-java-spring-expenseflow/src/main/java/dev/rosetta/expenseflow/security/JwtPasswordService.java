package dev.rosetta.expenseflow.security;

import dev.rosetta.expenseflow.config.AppProperties;
import dev.rosetta.expenseflow.domain.OperatorEntity;
import dev.rosetta.expenseflow.dto.ExpenseFlowDtos.OperatorRole;
import dev.rosetta.expenseflow.exception.DomainException;
import dev.rosetta.expenseflow.repository.OperatorRepository;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Service
public class JwtPasswordService {

    private static final String PBKDF2_ALGO = "PBKDF2WithHmacSHA256";
    private static final String PBKDF2_PREFIX = "pbkdf2_sha256";
    private static final int PBKDF2_ITERATIONS = 100_000;
    private static final int SALT_BYTES = 16;
    private static final int KEY_BITS = 256;
    private static final String HMAC_ALGO = "HmacSHA256";
    private static final String JWT_HEADER_B64 = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final String DUMMY_HASH = createPbkdf2Hash("dummy-password-timing-guard");

    private final AppProperties appProperties;
    private final OperatorRepository operatorRepository;
    private final ObjectMapper objectMapper;

    public record AuthenticatedOperator(UUID id, OperatorRole role) {}

    private record JwtHeader(String alg, String typ) {}

    private record JwtPayload(String sub, String role, long iat, long exp) {}

    public JwtPasswordService(
            AppProperties appProperties,
            OperatorRepository operatorRepository,
            ObjectMapper objectMapper
    ) {
        this.appProperties = appProperties;
        this.operatorRepository = operatorRepository;
        this.objectMapper = objectMapper;
    }

    public String hashPassword(String rawPassword) {
        return createPbkdf2Hash(rawPassword);
    }

    public boolean verifyPassword(String rawPassword, String storedHash) {
        if (rawPassword == null || storedHash == null) {
            return false;
        }
        String[] parts = storedHash.split("\\$");
        if (parts.length != 4 || !PBKDF2_PREFIX.equals(parts[0])) {
            return false;
        }
        try {
            int iterations = Integer.parseInt(parts[1]);
            if (iterations <= 0) {
                return false;
            }
            byte[] salt = Base64.getUrlDecoder().decode(parts[2]);
            byte[] expected = Base64.getUrlDecoder().decode(parts[3]);
            byte[] actual = pbkdf2(rawPassword.toCharArray(), salt, iterations, expected.length * 8);
            return MessageDigest.isEqual(expected, actual);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    public void verifyDummy(String rawPassword) {
        verifyPassword(rawPassword, DUMMY_HASH);
    }

    public String issueToken(UUID operatorId, OperatorRole role) {
        long now = Instant.now().getEpochSecond();
        long exp = now + appProperties.jwt().expirationSeconds();
        JwtPayload payload = new JwtPayload(operatorId.toString(), role.name(), now, exp);
        try {
            byte[] payloadBytes = objectMapper.writeValueAsBytes(payload);
            String signingInput = JWT_HEADER_B64 + "." + encodeB64Url(payloadBytes);
            byte[] signature = hmacSha256(signingInput);
            return signingInput + "." + encodeB64Url(signature);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize JWT payload", ex);
        }
    }

    public AuthenticatedOperator authenticateHeader(String authorizationHeader) {
        String token = extractToken(authorizationHeader);
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            throw unauthorized();
        }
        String signingInput = parts[0] + "." + parts[1];
        byte[] expectedSig = hmacSha256(signingInput);
        byte[] actualSig = decodeB64Url(parts[2]);
        if (!MessageDigest.isEqual(expectedSig, actualSig)) {
            throw unauthorized();
        }

        JwtPayload payload = parseAndVerifyClaims(parts[0], parts[1]);
        UUID operatorId = parseUuid(payload.sub());
        OperatorEntity operator = operatorRepository.findById(operatorId)
                .orElseThrow(JwtPasswordService::unauthorized);
        return new AuthenticatedOperator(operator.getId(), operator.getRole());
    }

    private JwtPayload parseAndVerifyClaims(String headerB64, String payloadB64) {
        try {
            JwtHeader header = objectMapper.readValue(decodeB64Url(headerB64), JwtHeader.class);
            if (header == null || !"HS256".equals(header.alg())) {
                throw unauthorized();
            }
            JwtPayload payload = objectMapper.readValue(decodeB64Url(payloadB64), JwtPayload.class);
            if (payload == null || payload.sub() == null || payload.exp() <= Instant.now().getEpochSecond()) {
                throw unauthorized();
            }
            return payload;
        } catch (JacksonException ex) {
            throw unauthorized();
        }
    }

    private static String extractToken(String authorizationHeader) {
        if (authorizationHeader == null || authorizationHeader.isBlank()) {
            throw unauthorized();
        }
        String trimmed = authorizationHeader.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        String token;
        if (lower.startsWith("bearer ")) {
            token = trimmed.substring(7).trim();
        } else if (lower.startsWith("token ")) {
            token = trimmed.substring(6).trim();
        } else {
            throw unauthorized();
        }
        if (token.isEmpty()) {
            throw unauthorized();
        }
        return token;
    }

    private byte[] hmacSha256(String data) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGO);
            byte[] keyBytes = appProperties.jwt().secret().getBytes(StandardCharsets.UTF_8);
            mac.init(new SecretKeySpec(keyBytes, HMAC_ALGO));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", ex);
        }
    }

    private static String createPbkdf2Hash(String rawPassword) {
        byte[] salt = new byte[SALT_BYTES];
        SECURE_RANDOM.nextBytes(salt);
        byte[] derived = pbkdf2(rawPassword.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_BITS);
        return PBKDF2_PREFIX + "$" + PBKDF2_ITERATIONS + "$" + encodeB64Url(salt) + "$" + encodeB64Url(derived);
    }

    private static byte[] pbkdf2(char[] password, byte[] salt, int iterations, int keyBits) {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, keyBits);
        try {
            SecretKeyFactory factory = SecretKeyFactory.getInstance(PBKDF2_ALGO);
            return factory.generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("PBKDF2 failure", ex);
        } finally {
            spec.clearPassword();
        }
    }

    private static UUID parseUuid(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ex) {
            throw unauthorized();
        }
    }

    private static String encodeB64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static byte[] decodeB64Url(String value) {
        try {
            return Base64.getUrlDecoder().decode(value);
        } catch (IllegalArgumentException ex) {
            throw unauthorized();
        }
    }

    private static DomainException unauthorized() {
        return new DomainException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "SECURITY",
                "Authentication required or token invalid");
    }
}
