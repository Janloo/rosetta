package dev.rosetta.realworld.service;

import dev.rosetta.realworld.config.JwtProperties;
import dev.rosetta.realworld.exception.UnauthorizedException;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class JwtAuthService {

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final String JWT_ALG = "HS256";
    private static final String TOKEN_PREFIX = "token ";
    private static final String BEARER_PREFIX = "bearer ";
    private static final Base64.Encoder B64_URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_URL_DECODER = Base64.getUrlDecoder();

    private final byte[] secretBytes;
    private final long expirationSeconds;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    @Autowired
    public JwtAuthService(JwtProperties jwtProperties, JsonMapper jsonMapper) {
        this(jwtProperties, jsonMapper, Clock.systemUTC());
    }

    JwtAuthService(JwtProperties jwtProperties, JsonMapper jsonMapper, Clock clock) {
        this.secretBytes = jwtProperties.secret().getBytes(StandardCharsets.UTF_8);
        this.expirationSeconds = jwtProperties.expirationSeconds();
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    public String issueToken(UUID userId, String username) {
        long issuedAt = Instant.now(clock).getEpochSecond();
        long expiresAt = issuedAt + expirationSeconds;

        Map<String, Object> header = new LinkedHashMap<>();
        header.put("alg", JWT_ALG);
        header.put("typ", "JWT");

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sub", userId.toString());
        payload.put("username", username);
        payload.put("iat", issuedAt);
        payload.put("exp", expiresAt);

        String headerPart = encodeJsonPart(header);
        String payloadPart = encodeJsonPart(payload);
        String signingInput = headerPart + "." + payloadPart;
        String signaturePart = B64_URL_ENCODER.encodeToString(signHmac(signingInput));
        return signingInput + "." + signaturePart;
    }

    public AuthenticatedUser requireUser(String authorizationHeader) {
        String rawToken = extractToken(authorizationHeader);
        String[] parts = rawToken.split("\\.", -1);
        if (parts.length != 3 || parts[0].isBlank() || parts[1].isBlank() || parts[2].isBlank()) {
            throw new UnauthorizedException("Invalid JWT token structure");
        }

        JsonNode headerNode = decodeJsonPart(parts[0]);
        if (!JWT_ALG.equals(headerNode.path("alg").asString(""))) {
            throw new UnauthorizedException("Unsupported JWT algorithm");
        }

        String signingInput = parts[0] + "." + parts[1];
        byte[] expectedSignature = signHmac(signingInput);
        byte[] actualSignature = decodeBase64Url(parts[2]);
        if (!MessageDigest.isEqual(expectedSignature, actualSignature)) {
            throw new UnauthorizedException("Invalid JWT signature");
        }

        JsonNode payloadNode = decodeJsonPart(parts[1]);
        long nowEpoch = Instant.now(clock).getEpochSecond();
        long expEpoch = payloadNode.path("exp").asLong(-1L);
        if (expEpoch <= nowEpoch) {
            throw new UnauthorizedException("JWT token has expired");
        }

        String sub = payloadNode.path("sub").asString("");
        String username = payloadNode.path("username").asString("");
        if (sub.isBlank() || username.isBlank()) {
            throw new UnauthorizedException("JWT token missing required claims");
        }

        try {
            return new AuthenticatedUser(UUID.fromString(sub), username, rawToken);
        } catch (IllegalArgumentException ex) {
            throw new UnauthorizedException("Invalid subject UUID in JWT");
        }
    }

    public Optional<AuthenticatedUser> optionalUser(String authorizationHeader) {
        if (authorizationHeader == null || authorizationHeader.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(requireUser(authorizationHeader));
        } catch (UnauthorizedException ex) {
            return Optional.empty();
        }
    }

    private String extractToken(String authorizationHeader) {
        if (authorizationHeader == null || authorizationHeader.isBlank()) {
            throw new UnauthorizedException("Missing Authorization header");
        }
        String trimmed = authorizationHeader.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        String token;
        if (lower.startsWith(TOKEN_PREFIX)) {
            token = trimmed.substring(TOKEN_PREFIX.length()).trim();
        } else if (lower.startsWith(BEARER_PREFIX)) {
            token = trimmed.substring(BEARER_PREFIX.length()).trim();
        } else {
            throw new UnauthorizedException("Authorization header must use Token or Bearer scheme");
        }
        if (token.isBlank()) {
            throw new UnauthorizedException("Empty JWT token");
        }
        return token;
    }

    private String encodeJsonPart(Map<String, Object> claims) {
        try {
            byte[] jsonBytes = jsonMapper.writeValueAsBytes(claims);
            return B64_URL_ENCODER.encodeToString(jsonBytes);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize JWT claims", ex);
        }
    }

    private JsonNode decodeJsonPart(String encodedPart) {
        byte[] decoded = decodeBase64Url(encodedPart);
        try {
            return jsonMapper.readTree(decoded);
        } catch (JacksonException ex) {
            throw new UnauthorizedException("Malformed JWT JSON payload");
        }
    }

    private byte[] decodeBase64Url(String encoded) {
        try {
            return B64_URL_DECODER.decode(encoded);
        } catch (IllegalArgumentException ex) {
            throw new UnauthorizedException("Invalid Base64URL encoding in JWT");
        }
    }

    private byte[] signHmac(String signingInput) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secretBytes, HMAC_ALGORITHM));
            return mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException | InvalidKeyException ex) {
            throw new IllegalStateException("HMAC-SHA256 signing failed", ex);
        }
    }

    public record AuthenticatedUser(UUID userId, String username, String token) {}
}
