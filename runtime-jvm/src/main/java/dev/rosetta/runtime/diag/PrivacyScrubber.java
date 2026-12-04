package dev.rosetta.runtime.diag;

import com.fasterxml.jackson.databind.JsonNode;
import dev.rosetta.runtime.core.Opt;
import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.core.PageResult;
import dev.rosetta.runtime.core.Sensitivity;
import dev.rosetta.runtime.core.StrictJsonCodec;
import dev.rosetta.runtime.port.http.HttpIngress;
import dev.rosetta.runtime.port.http.HttpReq;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * GDPR Art. 25 / Art. 9 Privacy-by-Design scrubber:
 * <ul>
 *   <li>{@code SECRET -> "[REDACTED]"} everywhere.</li>
 *   <li>{@code PII / SENSITIVE -> "hmac:<8hex>|len:<n>"} in {@link UnifiedDiagnosticEnvelope} slices and logs.</li>
 *   <li>{@code PII / SENSITIVE ->} deterministic keyed format-preserving pseudonymization in {@link ReplayCapsule}
 *       preserving length, character classes {@code [A-Za-z0-9]}, and numeric sign so refinement guards still pass
 *       during {@code < 5 ms} replay with zero plaintext PII/PHI persisted!</li>
 * </ul>
 */
public final class PrivacyScrubber {

    public static final String REDACTED = "[REDACTED]";
    public static final String ENV_HMAC_KEY = "ROSETTA_DIAG_HMAC_KEY";

    private static final String HMAC_ALGO = "HmacSHA256";
    private static final HexFormat HEX = HexFormat.of();
    private static final Pattern STRICT_UUID_PATTERN = Pattern.compile(
            "\\A[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\z"
    );
    private static final byte[] EPHEMERAL_FALLBACK_KEY = generateEphemeralKey();
    private static final Set<String> SECRET_HTTP_HEADERS = Set.of(
            "authorization", "proxy-authorization", "cookie", "set-cookie", "x-api-key"
    );

    private final byte[] keyBytes;

    private static byte[] generateEphemeralKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return key;
    }

    public PrivacyScrubber(byte[] keyBytes) {
        Objects.requireNonNull(keyBytes, "keyBytes");
        if (keyBytes.length == 0) {
            throw new IllegalArgumentException("HMAC keyBytes must not be empty");
        }
        this.keyBytes = keyBytes.clone();
    }

    public PrivacyScrubber(String secretKey) {
        this(Objects.requireNonNull(secretKey, "secretKey").getBytes(StandardCharsets.UTF_8));
    }

    public static PrivacyScrubber defaultInstance() {
        String envKey = System.getenv(ENV_HMAC_KEY);
        if (envKey == null || envKey.isBlank()) {
            return new PrivacyScrubber(EPHEMERAL_FALLBACK_KEY);
        }
        return new PrivacyScrubber(envKey);
    }

    public Object scrubForDiagnostic(
            Object value,
            Sensitivity selfSensitivity,
            Map<String, Sensitivity> fieldSensitivities
    ) {
        return scrubRecursive(value, "", selfSensitivity, safeMap(fieldSensitivities), false);
    }

    public Object scrubForCapsule(
            Object value,
            Sensitivity selfSensitivity,
            Map<String, Sensitivity> fieldSensitivities
    ) {
        return scrubRecursive(value, "", selfSensitivity, safeMap(fieldSensitivities), true);
    }

    public String hmacSummaryToken(String raw) {
        String safe = raw == null ? "" : raw;
        byte[] mac = hmac("diag:" + safe);
        String hex8 = HEX.formatHex(mac, 0, 4);
        return "hmac:" + hex8 + "|len:" + safe.length();
    }

    public String pseudonymizeString(String raw) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        if (STRICT_UUID_PATTERN.matcher(raw).matches()) {
            return pseudonymizeUuid(raw);
        }
        StringBuilder out = new StringBuilder(raw.length());
        int blockIdx = 0;
        byte[] stream = hmac("fpe:str:" + raw + ":" + blockIdx);
        int streamPos = 0;
        boolean changedAny = false;
        boolean firstDigitSeen = false;

        for (int i = 0; i < raw.length(); i++) {
            if (streamPos >= stream.length) {
                blockIdx++;
                stream = hmac("fpe:str:" + raw + ":" + blockIdx);
                streamPos = 0;
            }
            int u = stream[streamPos++] & 0xFF;
            char c = raw.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                int offset = 1 + (u % 25);
                out.append((char) ('A' + ((c - 'A' + offset) % 26)));
                changedAny = true;
            } else if (c >= 'a' && c <= 'z') {
                int offset = 1 + (u % 25);
                out.append((char) ('a' + ((c - 'a' + offset) % 26)));
                changedAny = true;
            } else if (c >= '0' && c <= '9') {
                if (!firstDigitSeen && c >= '1' && i + 1 < raw.length() && Character.isDigit(raw.charAt(i + 1))) {
                    int offset = 1 + (u % 8);
                    out.append((char) ('1' + ((c - '1' + offset) % 9)));
                } else {
                    int offset = 1 + (u % 9);
                    out.append((char) ('0' + ((c - '0' + offset) % 10)));
                }
                firstDigitSeen = true;
                changedAny = true;
            } else {
                out.append(c);
            }
        }

        if (!changedAny) {
            return "#".repeat(raw.length());
        }
        return out.toString();
    }

    private String pseudonymizeUuid(String rawUuid) {
        byte[] stream = hmac("fpe:uuid:" + rawUuid);
        StringBuilder out = new StringBuilder(rawUuid.length());
        int pos = 0;
        for (int i = 0; i < rawUuid.length(); i++) {
            char c = rawUuid.charAt(i);
            if (c == '-') {
                out.append('-');
            } else {
                int nibble = Character.digit(c, 16);
                int shift = 1 + ((stream[pos++ % stream.length] & 0xFF) % 15);
                int next = (nibble + shift) & 0x0F;
                out.append(Character.forDigit(next, 16));
            }
        }
        return out.toString();
    }

    private Object scrubRecursive(
            Object value,
            String path,
            Sensitivity explicitSensitivity,
            Map<String, Sensitivity> sensitivities,
            boolean forCapsule
    ) {
        if (value == null) {
            return null;
        }
        Sensitivity effective = resolveSensitivity(path, explicitSensitivity, sensitivities);

        if (value instanceof Outcome<?> outcome) {
            if (outcome instanceof Outcome.Ok<?> ok) {
                return Outcome.ok(scrubRecursive(ok.value(), path, effective, sensitivities, forCapsule));
            }
            Outcome.Err<?> err = (Outcome.Err<?>) outcome;
            Map<String, Object> scrubbedFields = scrubMap(err.fields(), path, sensitivities, forCapsule);
            Map<String, Object> scrubbedCause = scrubMap(err.causeMeta(), path, sensitivities, forCapsule);
            return Outcome.err(err.variant(), scrubbedFields, scrubbedCause);
        }

        if (value instanceof Opt<?> opt) {
            if (opt instanceof Opt.Some<?> s) {
                Object inner = scrubRecursive(s.value(), path, effective, sensitivities, forCapsule);
                return forCapsule ? Opt.some(inner) : inner;
            }
            return forCapsule ? Opt.none() : null;
        }

        if (effective == Sensitivity.SECRET) {
            return REDACTED;
        }
        if (effective == Sensitivity.PII || effective == Sensitivity.SENSITIVE || effective == Sensitivity.PSEUDO) {
            return forCapsule ? pseudonymizeScalarOrCompound(value) : hmacTokenForValue(value);
        }

        if (value instanceof HttpIngress ingress) {
            return scrubHttpIngress(ingress, sensitivities, forCapsule);
        }
        if (value instanceof HttpReq req) {
            Map<String, Object> out = new LinkedHashMap<>(3);
            if (!req.path().isEmpty()) {
                out.put("path", scrubMap(req.path(), "path", sensitivities, forCapsule));
            }
            if (!req.query().isEmpty()) {
                out.put("query", scrubMap(req.query(), "query", sensitivities, forCapsule));
            }
            if (req.body() != null) {
                out.put("body", scrubRecursive(req.body(), "body", Sensitivity.NONE, sensitivities, forCapsule));
            }
            return Collections.unmodifiableMap(out);
        }
        if (value instanceof PageResult<?> page) {
            List<?> scrubbedItems = (List<?>) scrubRecursive(
                    page.items(), qualify(path, "items"), Sensitivity.NONE, sensitivities, forCapsule);
            return new PageResult<>(scrubbedItems, page.page(), page.size(), page.totalItems(), page.totalPages());
        }
        if (value instanceof Map<?, ?> map) {
            return scrubMap(map, path, sensitivities, forCapsule);
        }
        if (value instanceof List<?> list) {
            List<Object> scrubbed = new ArrayList<>(list.size());
            for (Object elem : list) {
                scrubbed.add(scrubRecursive(elem, path, Sensitivity.NONE, sensitivities, forCapsule));
            }
            return Collections.unmodifiableList(scrubbed);
        }

        return value;
    }

    private Map<String, Object> scrubMap(
            Map<?, ?> map,
            String prefix,
            Map<String, Sensitivity> sensitivities,
            boolean forCapsule
    ) {
        Map<String, Object> out = new LinkedHashMap<>(map.size());
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = String.valueOf(entry.getKey());
            String childPath = qualify(prefix, key);
            Sensitivity fieldSens = lookupFieldSensitivity(key, childPath, sensitivities);
            out.put(key, scrubRecursive(entry.getValue(), childPath, fieldSens, sensitivities, forCapsule));
        }
        return Collections.unmodifiableMap(out);
    }

    private HttpIngress scrubHttpIngress(
            HttpIngress ingress,
            Map<String, Sensitivity> sensitivities,
            boolean forCapsule
    ) {
        Map<String, String> scrubbedPath = scrubStringMap(ingress.pathParams(), sensitivities, forCapsule, false);
        Map<String, String> scrubbedQuery = scrubStringMap(ingress.queryParams(), sensitivities, forCapsule, false);
        Map<String, String> scrubbedHeaders = scrubStringMap(ingress.headers(), sensitivities, forCapsule, true);

        String scrubbedBody = ingress.rawBody();
        if (scrubbedBody != null && !scrubbedBody.isBlank()) {
            try {
                JsonNode parsed = StrictJsonCodec.mapper().readTree(scrubbedBody);
                if (parsed != null && (parsed.isObject() || parsed.isArray())) {
                    Object treeAsJava = StrictJsonCodec.mapper().treeToValue(parsed, Object.class);
                    Object scrubbedTree = scrubRecursive(treeAsJava, "", Sensitivity.NONE, sensitivities, forCapsule);
                    scrubbedBody = StrictJsonCodec.writeString(scrubbedTree);
                } else {
                    scrubbedBody = REDACTED;
                }
            } catch (IOException ignored) {
                scrubbedBody = REDACTED;
            }
        }
        return new HttpIngress(
                ingress.method(),
                ingress.rawPath(),
                scrubbedPath,
                scrubbedQuery,
                scrubbedBody,
                scrubbedHeaders
        );
    }

    private Map<String, String> scrubStringMap(
            Map<String, String> source,
            Map<String, Sensitivity> sensitivities,
            boolean forCapsule,
            boolean isHeaders
    ) {
        if (source.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>(source.size());
        for (Map.Entry<String, String> e : source.entrySet()) {
            String key = e.getKey();
            Sensitivity sens = lookupFieldSensitivity(key, key, sensitivities);
            if (isHeaders && SECRET_HTTP_HEADERS.contains(key.toLowerCase(Locale.ROOT))) {
                if (forCapsule && "authorization".equalsIgnoreCase(key) && e.getValue() != null) {
                    String trimmed = e.getValue().trim();
                    String lower = trimmed.toLowerCase(Locale.ROOT);
                    if (lower.startsWith("bearer ")) {
                        out.put(key, "Bearer " + REDACTED);
                        continue;
                    }
                    if (lower.startsWith("token ")) {
                        out.put(key, "Token " + REDACTED);
                        continue;
                    }
                }
                sens = Sensitivity.SECRET;
            }
            Object scrubbed = scrubRecursive(e.getValue(), key, sens, sensitivities, forCapsule);
            out.put(key, String.valueOf(scrubbed));
        }
        return Collections.unmodifiableMap(out);
    }

    private Object pseudonymizeScalarOrCompound(Object value) {
        if (value instanceof String s) {
            return pseudonymizeString(s);
        }
        if (value instanceof BigDecimal bd) {
            int sig = bd.signum();
            if (sig == 0) {
                return bd;
            }
            byte[] h = hmac("fpe:dec:" + bd.toPlainString());
            int delta = 1 + ((h[0] & 0x7F) % 97);
            BigDecimal positive = BigDecimal.valueOf(delta).movePointLeft(Math.max(0, bd.scale()));
            if (positive.compareTo(BigDecimal.ZERO) == 0) {
                positive = BigDecimal.ONE;
            }
            BigDecimal candidate = sig > 0 ? positive : positive.negate();
            if (candidate.compareTo(bd) == 0) {
                candidate = sig > 0 ? candidate.add(BigDecimal.ONE) : candidate.subtract(BigDecimal.ONE);
            }
            return candidate.setScale(Math.max(0, bd.scale()));
        }
        if (value instanceof Integer n) {
            if (n == 0) {
                return 0;
            }
            byte[] h = hmac("fpe:int:" + n);
            int mag = 1 + ((h[0] & 0x7F) % 99);
            if (Math.abs(n) == mag) {
                mag++;
            }
            return n > 0 ? mag : -mag;
        }
        if (value instanceof Long l) {
            if (l == 0L) {
                return 0L;
            }
            byte[] h = hmac("fpe:long:" + l);
            long mag = 1L + ((h[0] & 0x7F) % 99L);
            if (Math.abs(l) == mag) {
                mag++;
            }
            return l > 0 ? mag : -mag;
        }
        return pseudonymizeString(String.valueOf(value));
    }

    private String hmacTokenForValue(Object value) {
        if (value instanceof BigDecimal bd) {
            return hmacSummaryToken(bd.toPlainString());
        }
        return hmacSummaryToken(String.valueOf(value));
    }

    private static Sensitivity resolveSensitivity(
            String path,
            Sensitivity explicit,
            Map<String, Sensitivity> sensitivities
    ) {
        if (explicit != null && explicit != Sensitivity.NONE) {
            return explicit;
        }
        if (path.isEmpty()) {
            return sensitivities.getOrDefault("$self", Sensitivity.NONE);
        }
        return lookupFieldSensitivity(lastSegment(path), path, sensitivities);
    }

    private static Sensitivity lookupFieldSensitivity(
            String fieldName,
            String fullPath,
            Map<String, Sensitivity> sensitivities
    ) {
        if (sensitivities.isEmpty()) {
            return Sensitivity.NONE;
        }
        Sensitivity exact = sensitivities.get(fullPath);
        if (exact != null && exact != Sensitivity.NONE) {
            return exact;
        }
        Sensitivity byName = sensitivities.get(fieldName);
        return byName == null ? Sensitivity.NONE : byName;
    }

    private static String lastSegment(String path) {
        int dot = path.lastIndexOf('.');
        return dot >= 0 ? path.substring(dot + 1) : path;
    }

    private static String qualify(String prefix, String key) {
        return (prefix == null || prefix.isEmpty()) ? key : prefix + "." + key;
    }

    private static Map<String, Sensitivity> safeMap(Map<String, Sensitivity> m) {
        return m == null ? Map.of() : m;
    }

    private byte[] hmac(String input) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGO);
            mac.init(new SecretKeySpec(keyBytes, HMAC_ALGO));
            return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException | InvalidKeyException ex) {
            throw new IllegalStateException("Failed computing HMAC-SHA256", ex);
        }
    }
}
