package dev.rosetta.runtime.port.http;

import dev.rosetta.runtime.core.FieldDescriptor;
import dev.rosetta.runtime.core.FieldKind;
import dev.rosetta.runtime.core.FieldViolation;
import dev.rosetta.runtime.core.Opt;
import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.core.SchemaDescriptor;
import dev.rosetta.runtime.core.StrictJsonCodec;
import dev.rosetta.runtime.core.Unit;
import dev.rosetta.runtime.diag.UnifiedDiagnosticEnvelope;
import dev.rosetta.runtime.port.ClockPort;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Pure, deterministic implementation of {@link HttpPort} shared by {@link LoomHttpServer},
 * pure in-memory test suites, and {@code ReplayRunner}.
 */
public class StandardHttpPort implements HttpPort {

    private static final Pattern FORBIDDEN_PUBLIC_LEAK_PATTERN = Pattern.compile(
            "(?i)(\\bat\\s+[a-z0-9_$.]+\\(|Exception\\b|[A-Za-z]+Error\\b|Error:\\s|SQLState|jdbc:|"
                    + "\\bSELECT\\s+|\\bINSERT\\s+INTO\\b|\\bUPDATE\\s+[a-z0-9_]+\\s+SET\\b|\\bDELETE\\s+FROM\\b|"
                    + "\\bALTER\\s+TABLE\\b|\\bCREATE\\s+TABLE\\b|relation\\s+\"|\\b(?:ck|uq|pk|fk)_[a-z0-9_]+\\b|"
                    + "[A-Za-z]:\\\\|/(?:tmp|var|etc|home|srv|usr|opt|root)/|\\.rosetta-|"
                    + "eyJ[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{6,}|pbkdf2\\$|pure-sha256\\$|\\$argon2|"
                    + "\"causal_slice\"|\"replay_capsule\"|\"stage\":)"
    );

    private final String defaultPath;
    private final ClockPort clock;

    public StandardHttpPort() {
        this("/", ClockPort.system());
    }

    public StandardHttpPort(ClockPort clock) {
        this("/", Objects.requireNonNull(clock, "clock"));
    }

    public StandardHttpPort(String defaultPath, ClockPort clock) {
        this.defaultPath = (defaultPath == null || defaultPath.isBlank()) ? "/" : defaultPath;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public HttpPort withRequestContext(String rawPath, ClockPort requestClock) {
        return new StandardHttpPort(rawPath, requestClock == null ? this.clock : requestClock);
    }

    @Override
    public Outcome<HttpReq> bind(
            Object triggerInput,
            SchemaDescriptor pathSchema,
            SchemaDescriptor querySchema,
            SchemaDescriptor bodySchema
    ) {
        return bindInternal(triggerInput, pathSchema, querySchema, bodySchema, false);
    }

    @Override
    public Outcome<HttpReq> bindOpt(
            Object triggerInput,
            SchemaDescriptor pathSchema,
            SchemaDescriptor querySchema,
            SchemaDescriptor bodySchema
    ) {
        return bindInternal(triggerInput, pathSchema, querySchema, bodySchema, true);
    }

    @Override
    public Outcome<Unit> parseBody(Object triggerInput) {
        HttpIngress ingress = toIngress(triggerInput);
        return StrictJsonCodec.parseRawJsonObject(ingress.rawBody());
    }

    private Outcome<HttpReq> bindInternal(
            Object triggerInput,
            SchemaDescriptor pathSchema,
            SchemaDescriptor querySchema,
            SchemaDescriptor bodySchema,
            boolean optionalBody
    ) {
        HttpIngress ingress = toIngress(triggerInput);

        Map<String, Object> boundPath = Map.of();
        if (pathSchema != null && !pathSchema.fields().isEmpty()) {
            Outcome<Map<String, Object>> pathOut = bindPathParams(ingress.pathParams(), pathSchema);
            if (pathOut instanceof Outcome.Err<Map<String, Object>> err) {
                return err.retype();
            }
            boundPath = pathOut.unwrap();
        }

        Map<String, Object> boundQuery = Map.of();
        if (querySchema != null && !querySchema.fields().isEmpty()) {
            Outcome<Map<String, Object>> queryOut = bindQueryParams(ingress.queryParams(), querySchema);
            if (queryOut instanceof Outcome.Err<Map<String, Object>> err) {
                return err.retype();
            }
            boundQuery = queryOut.unwrap();
        }

        Object boundBody = Unit.INSTANCE;
        if (bodySchema != null) {
            Outcome<Map<String, Object>> bodyOut = optionalBody
                    ? StrictJsonCodec.decodeOptionalBody(ingress.rawBody(), bodySchema)
                    : StrictJsonCodec.decodeRequiredBody(ingress.rawBody(), bodySchema);
            if (bodyOut instanceof Outcome.Err<Map<String, Object>> err) {
                return err.retype();
            }
            boundBody = bodyOut.unwrap();
        }

        return Outcome.ok(new HttpReq(boundPath, boundQuery, boundBody, ingress.rawPath()));
    }

    private static Outcome<Map<String, Object>> bindPathParams(
            Map<String, String> rawParams,
            SchemaDescriptor schema
    ) {
        Map<String, Object> out = new LinkedHashMap<>(schema.fields().size());
        List<FieldViolation> violations = new ArrayList<>();

        for (FieldDescriptor fd : schema.fields()) {
            String raw = rawParams.get(fd.name());
            if (raw == null || raw.isEmpty()) {
                return Outcome.err(
                        "PathTypeErr",
                        Map.of("param", fd.name(), "msg", "Missing path parameter"),
                        Map.of("port", "Http", "param", fd.name())
                );
            }
            Outcome<Object> parsed = parseStringParam(raw, fd, fd.name(), "PathTypeErr", false, violations);
            if (parsed instanceof Outcome.Err<Object> err) {
                return err.retype();
            }
            Object val = parsed.unwrap();
            if (val != null) {
                out.put(fd.name(), val);
            }
        }

        if (!violations.isEmpty()) {
            return Outcome.err(
                    "ValidationErr",
                    Map.of("violations", List.copyOf(violations)),
                    Map.of("port", "Http", "source", "path")
            );
        }
        return Outcome.ok(Collections.unmodifiableMap(out));
    }

    private static Outcome<Map<String, Object>> bindQueryParams(
            Map<String, String> rawParams,
            SchemaDescriptor schema
    ) {
        Map<String, Object> out = new LinkedHashMap<>(schema.fields().size());
        List<FieldViolation> violations = new ArrayList<>();
        boolean collectTypeErrors = schema.additionalPropertiesAllowed();

        for (FieldDescriptor fd : schema.fields()) {
            boolean present = rawParams.containsKey(fd.name());
            if (!present) {
                if (fd.defaultValue() != null) {
                    out.put(fd.name(), fd.defaultValue());
                } else if (fd.kind() == FieldKind.OPT) {
                    out.put(fd.name(), Opt.none());
                } else if (fd.required()) {
                    violations.add(new FieldViolation(fd.name(), "REQUIRED", "Query parameter is required"));
                }
                continue;
            }

            String raw = rawParams.get(fd.name());
            FieldDescriptor targetFd = fd.kind() == FieldKind.OPT
                    ? Objects.requireNonNull(fd.elementDescriptor(), "OPT requires elementDescriptor")
                    : fd;

            Outcome<Object> parsed = parseStringParam(raw, targetFd, fd.name(), "QueryTypeErr", collectTypeErrors, violations);
            if (parsed instanceof Outcome.Err<Object> err) {
                return err.retype();
            }
            Object val = parsed.unwrap();
            if (val != null) {
                out.put(fd.name(), fd.kind() == FieldKind.OPT ? Opt.some(val) : val);
            }
        }

        if (!violations.isEmpty()) {
            return Outcome.err(
                    "ValidationErr",
                    Map.of("violations", List.copyOf(violations)),
                    Map.of("port", "Http", "source", "query")
            );
        }
        return Outcome.ok(Collections.unmodifiableMap(out));
    }

    private static Outcome<Object> parseStringParam(
            String raw,
            FieldDescriptor fd,
            String paramName,
            String typeErrVariant,
            boolean collectTypeErrors,
            List<FieldViolation> violations
    ) {
        return switch (fd.kind()) {
            case UUID -> {
                Outcome<UUID> u = StrictJsonCodec.parseStrictUuid(raw);
                if (u.isErr()) {
                    if (collectTypeErrors) {
                        violations.add(new FieldViolation(paramName, "INVALID_FORMAT", "Invalid UUID parameter"));
                        yield Outcome.ok(null);
                    }
                    yield Outcome.err(
                            typeErrVariant,
                            Map.of("param", paramName, "msg", "Invalid UUID parameter"),
                            Map.of("port", "Http", "param", paramName)
                    );
                }
                yield Outcome.ok(u.unwrap());
            }
            case DATE -> {
                Outcome<String> d = StrictJsonCodec.parseStrictDate(raw);
                if (d.isErr()) {
                    violations.add(new FieldViolation(paramName, "INVALID_FORMAT", "Invalid calendar date (YYYY-MM-DD)"));
                    yield Outcome.ok(null);
                }
                yield Outcome.ok(d.unwrap());
            }
            case INT -> {
                final BigInteger big;
                try {
                    if (raw == null || !raw.matches("^-?[0-9]+$")) {
                        throw new NumberFormatException("Not a strict integer literal");
                    }
                    big = new BigInteger(raw);
                } catch (NumberFormatException ex) {
                    if (collectTypeErrors) {
                        violations.add(new FieldViolation(paramName, "INVALID_FORMAT", "Invalid integer parameter"));
                        yield Outcome.ok(null);
                    }
                    yield Outcome.err(
                            typeErrVariant,
                            Map.of("param", paramName, "msg", "Invalid integer parameter"),
                            Map.of("port", "Http", "param", paramName)
                    );
                }
                if (fd.minInt() != null && big.compareTo(BigInteger.valueOf(fd.minInt())) < 0) {
                    violations.add(new FieldViolation(paramName, "OUT_OF_RANGE", "Must be >= " + fd.minInt()));
                    yield Outcome.ok(null);
                }
                if (fd.maxInt() != null && big.compareTo(BigInteger.valueOf(fd.maxInt())) > 0) {
                    violations.add(new FieldViolation(paramName, "OUT_OF_RANGE", "Must be <= " + fd.maxInt()));
                    yield Outcome.ok(null);
                }
                if (big.compareTo(BigInteger.valueOf(Integer.MIN_VALUE)) < 0
                        || big.compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) > 0) {
                    violations.add(new FieldViolation(paramName, "OUT_OF_RANGE", "Integer out of 32-bit range"));
                    yield Outcome.ok(null);
                }
                yield Outcome.ok(big.intValue());
            }
            case DEC -> {
                final BigDecimal v;
                try {
                    v = new BigDecimal(raw);
                } catch (NumberFormatException ex) {
                    if (collectTypeErrors) {
                        violations.add(new FieldViolation(paramName, "INVALID_FORMAT", "Invalid decimal parameter"));
                        yield Outcome.ok(null);
                    }
                    yield Outcome.err(
                            typeErrVariant,
                            Map.of("param", paramName, "msg", "Invalid decimal parameter"),
                            Map.of("port", "Http", "param", paramName)
                    );
                }
                if (fd.minDec() != null && v.compareTo(fd.minDec()) < 0) {
                    violations.add(new FieldViolation(paramName, "OUT_OF_RANGE", "Must be >= " + fd.minDec().toPlainString()));
                    yield Outcome.ok(null);
                }
                if (fd.exclusiveMinDec() != null && v.compareTo(fd.exclusiveMinDec()) <= 0) {
                    violations.add(new FieldViolation(paramName, "OUT_OF_RANGE", "Must be > " + fd.exclusiveMinDec().toPlainString()));
                    yield Outcome.ok(null);
                }
                if (fd.maxDec() != null && v.compareTo(fd.maxDec()) > 0) {
                    violations.add(new FieldViolation(paramName, "OUT_OF_RANGE", "Must be <= " + fd.maxDec().toPlainString()));
                    yield Outcome.ok(null);
                }
                yield Outcome.ok(v);
            }
            case BOOL -> {
                String norm = raw.toLowerCase(Locale.ROOT);
                if (!"true".equals(norm) && !"false".equals(norm)) {
                    if (collectTypeErrors) {
                        violations.add(new FieldViolation(paramName, "INVALID_FORMAT", "Invalid boolean parameter"));
                        yield Outcome.ok(null);
                    }
                    yield Outcome.err(
                            typeErrVariant,
                            Map.of("param", paramName, "msg", "Invalid boolean parameter"),
                            Map.of("port", "Http", "param", paramName)
                    );
                }
                yield Outcome.ok(Boolean.parseBoolean(norm));
            }
            case ENUM -> {
                if (!fd.enumValues().contains(raw)) {
                    if (collectTypeErrors) {
                        violations.add(new FieldViolation(paramName, "INVALID_FORMAT", "Unrecognized enum parameter value"));
                        yield Outcome.ok(null);
                    }
                    yield Outcome.err(
                            typeErrVariant,
                            Map.of("param", paramName, "msg", "Unrecognized enum parameter value"),
                            Map.of("port", "Http", "param", paramName)
                    );
                }
                yield Outcome.ok(raw);
            }
            case TIME -> {
                try {
                    yield Outcome.ok(Instant.parse(raw));
                } catch (DateTimeParseException ex) {
                    if (collectTypeErrors) {
                        violations.add(new FieldViolation(paramName, "INVALID_FORMAT", "Invalid ISO-8601 timestamp parameter"));
                        yield Outcome.ok(null);
                    }
                    yield Outcome.err(
                            typeErrVariant,
                            Map.of("param", paramName, "msg", "Invalid ISO-8601 timestamp parameter"),
                            Map.of("port", "Http", "param", paramName)
                    );
                }
            }
            case STR -> {
                int cpLen = raw.codePointCount(0, raw.length());
                if (fd.minLen() != null && cpLen < fd.minLen()) {
                    violations.add(new FieldViolation(paramName, "TOO_SHORT", "Length must be >= " + fd.minLen()));
                    yield Outcome.ok(null);
                }
                if (fd.maxLen() != null && cpLen > fd.maxLen()) {
                    violations.add(new FieldViolation(paramName, "TOO_LONG", "Length must be <= " + fd.maxLen()));
                    yield Outcome.ok(null);
                }
                if (fd.pattern() != null && !fd.pattern().matcher(raw).matches()) {
                    violations.add(new FieldViolation(paramName, "INVALID_FORMAT", "Value does not match required format"));
                    yield Outcome.ok(null);
                }
                yield Outcome.ok(raw);
            }
            default -> Outcome.err(
                    typeErrVariant,
                    Map.of("param", paramName, "msg", "Unsupported URL parameter type"),
                    Map.of("port", "Http", "param", paramName)
            );
        };
    }

    @Override
    public HttpOut reply(int status, Object body) {
        return new HttpOut(status, body, Map.of(), null);
    }

    @Override
    public HttpOut reply(int status, Object body, Map<String, String> headers) {
        return new HttpOut(status, body, headers, null);
    }

    @Override
    public HttpOut empty(int status) {
        return new HttpOut(status, null, Map.of(), null);
    }

    @Override
    public HttpOut fail(
            int status,
            String code,
            String category,
            String message,
            List<FieldViolation> violations
    ) {
        return fail(status, code, category, message, violations, null);
    }

    @Override
    public HttpOut fail(
            int status,
            String code,
            String category,
            String message,
            List<FieldViolation> violations,
            UnifiedDiagnosticEnvelope internalDiag
    ) {
        String safeMsg = sanitizePublicMessage(status, message);
        List<FieldViolation> safeViolations = sanitizeViolations(violations);
        ApiErrorResponse errBody = new ApiErrorResponse(
                code == null || code.isBlank() ? "INTERNAL_ERROR" : code,
                category == null || category.isBlank() ? "INTERNAL" : category,
                safeMsg,
                safeViolations,
                clock.now(),
                defaultPath
        );
        return new HttpOut(status, errBody, Map.of(), internalDiag);
    }

    public static String sanitizePublicMessage(int status, String message) {
        if (status >= 500) {
            return defaultMessageForStatus(status);
        }
        if (message == null || message.isBlank()) {
            return defaultMessageForStatus(status);
        }
        if (FORBIDDEN_PUBLIC_LEAK_PATTERN.matcher(message).find()) {
            return defaultMessageForStatus(status);
        }
        return message;
    }

    private static List<FieldViolation> sanitizeViolations(List<FieldViolation> violations) {
        if (violations == null || violations.isEmpty()) {
            return List.of();
        }
        List<FieldViolation> cleaned = new ArrayList<>(violations.size());
        for (FieldViolation v : violations) {
            String msg = FORBIDDEN_PUBLIC_LEAK_PATTERN.matcher(v.message()).find()
                    ? "Invalid field value"
                    : v.message();
            cleaned.add(new FieldViolation(v.field(), v.code(), msg));
        }
        return List.copyOf(cleaned);
    }

    private static String defaultMessageForStatus(int status) {
        return switch (status) {
            case 400 -> "Malformed or invalid request";
            case 401 -> "Authentication required";
            case 403 -> "Access forbidden";
            case 404 -> "Resource not found";
            case 409 -> "Resource state conflict";
            case 422 -> "Request validation failed";
            case 502 -> "Upstream service error";
            case 503 -> "Service capability temporarily unavailable";
            default -> "Internal server error";
        };
    }

    private HttpIngress toIngress(Object triggerInput) {
        if (triggerInput instanceof HttpIngress hi) {
            return hi;
        }
        if (triggerInput == null) {
            return new HttpIngress("GET", defaultPath, Map.of(), Map.of(), "", Map.of());
        }
        throw new IllegalArgumentException("Expected HttpIngress triggerInput, got: " + triggerInput.getClass().getName());
    }
}
