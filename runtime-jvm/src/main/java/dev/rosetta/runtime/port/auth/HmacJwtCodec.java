package dev.rosetta.runtime.port.auth;

import com.fasterxml.jackson.databind.JsonNode;
import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.core.StrictJsonCodec;
import dev.rosetta.runtime.port.ClockPort;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Shared deterministic HS256 JWT codec used by {@link JwtAuthPort} and {@link PureAuthPort}.
 */
final class HmacJwtCodec {

    private static final String HMAC_ALGO = "HmacSHA256";
    private static final Base64.Encoder B64_ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_DEC = Base64.getUrlDecoder();
    private static final String HEADER_B64 = B64_ENC.encodeToString(
            "{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));

    private HmacJwtCodec() {
    }

    static String issue(UUID userId, ClockPort clock, byte[] secret, long ttlSeconds) {
        long iat = clock.now().getEpochSecond();
        long exp = iat + ttlSeconds;
        Map<String, Object> claims = new LinkedHashMap<>(3);
        claims.put("sub", userId.toString());
        claims.put("iat", iat);
        claims.put("exp", exp);
        String payloadJson = StrictJsonCodec.writeString(claims);
        String payloadB64 = B64_ENC.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        String signingInput = HEADER_B64 + "." + payloadB64;
        String sigB64 = B64_ENC.encodeToString(hmacSha256(signingInput, secret));
        return signingInput + "." + sigB64;
    }

    static Outcome<UUID> verify(String token, ClockPort clock, byte[] secret) {
        if (token == null || token.isBlank()) {
            return unauthorized("Authentication required");
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
            return unauthorized("Invalid or expired token");
        }
        try {
            byte[] headerBytes = B64_DEC.decode(parts[0]);
            JsonNode header = StrictJsonCodec.readTree(new String(headerBytes, StandardCharsets.UTF_8));
            if (header == null || !header.isObject() || !"HS256".equals(header.path("alg").asText())) {
                return unauthorized("Invalid or expired token");
            }

            byte[] expectedSig = hmacSha256(parts[0] + "." + parts[1], secret);
            byte[] actualSig = B64_DEC.decode(parts[2]);
            if (!MessageDigest.isEqual(expectedSig, actualSig)) {
                return unauthorized("Invalid or expired token");
            }

            byte[] payloadBytes = B64_DEC.decode(parts[1]);
            JsonNode payload = StrictJsonCodec.readTree(new String(payloadBytes, StandardCharsets.UTF_8));
            if (payload == null || !payload.isObject()) {
                return unauthorized("Invalid or expired token");
            }
            JsonNode expNode = payload.get("exp");
            if (expNode == null || !expNode.isIntegralNumber()) {
                return unauthorized("Invalid or expired token");
            }
            long exp = expNode.asLong();
            long now = clock.now().getEpochSecond();
            if (now >= exp) {
                return unauthorized("Invalid or expired token");
            }

            JsonNode subNode = payload.get("sub");
            if (subNode == null || !subNode.isTextual()) {
                return unauthorized("Invalid or expired token");
            }
            Outcome<UUID> parsed = StrictJsonCodec.parseStrictUuid(subNode.asText());
            if (parsed instanceof Outcome.Err<UUID>) {
                return unauthorized("Invalid or expired token");
            }
            return Outcome.ok(parsed.unwrap());
        } catch (IllegalArgumentException ex) {
            return unauthorized("Invalid or expired token");
        }
    }

    private static byte[] hmacSha256(String input, byte[] secret) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGO);
            mac.init(new SecretKeySpec(secret, HMAC_ALGO));
            return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException | InvalidKeyException ex) {
            throw new IllegalStateException("Failed computing HMAC-SHA256", ex);
        }
    }

    private static Outcome<UUID> unauthorized(String msg) {
        return Outcome.err("Unauthorized", Map.of("msg", msg), Map.of("port", "Auth", "op", "verifyToken"));
    }
}
