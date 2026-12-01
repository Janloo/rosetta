package dev.rosetta.runtime.core;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Deterministic, zero-coercion JSON codec enforcing closed record schemas
 * ({@code additionalProperties: false}), exact numeric types, and inline refinements.
 */
public final class StrictJsonCodec {

    private static final Pattern STRICT_UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
    );

    private static final ObjectMapper MAPPER = createConfiguredMapper();

    private StrictJsonCodec() {
    }

    private static ObjectMapper createConfiguredMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        mapper.enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        mapper.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        mapper.enable(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN);
        mapper.configure(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES, false);

        SimpleModule module = new SimpleModule("RosettaRuntimeModule");
        module.addSerializer(Instant.class, new JsonSerializer<>() {
            @Override
            public void serialize(Instant value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
                gen.writeString(DateTimeFormatter.ISO_INSTANT.format(value));
            }
        });
        @SuppressWarnings("rawtypes")
        JsonSerializer<Opt> optSerializer = new JsonSerializer<>() {
            @Override
            public void serialize(Opt value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
                if (value instanceof Opt.Some<?> s) {
                    serializers.defaultSerializeValue(s.value(), gen);
                } else {
                    gen.writeNull();
                }
            }
        };
        module.addSerializer(Opt.class, optSerializer);
        mapper.registerModule(module);
        return mapper;
    }

    public static ObjectMapper mapper() {
        return MAPPER;
    }

    public static Outcome<UUID> parseStrictUuid(String raw) {
        if (raw == null || !STRICT_UUID_PATTERN.matcher(raw).matches()) {
            return Outcome.err("InvalidUuid", Map.of("msg", "Invalid UUID format"));
        }
        try {
            return Outcome.ok(UUID.fromString(raw));
        } catch (IllegalArgumentException ex) {
            return Outcome.err("InvalidUuid", Map.of("msg", "Invalid UUID format"));
        }
    }

    public static Outcome<Map<String, Object>> decodeRequiredBody(byte[] rawBytes, SchemaDescriptor schema) {
        Objects.requireNonNull(schema, "schema");
        if (rawBytes == null || rawBytes.length == 0) {
            return malformedBody("Request body is empty");
        }
        String text = new String(rawBytes, StandardCharsets.UTF_8);
        return decodeRequiredBody(text, schema);
    }

    public static Outcome<Map<String, Object>> decodeRequiredBody(String rawJson, SchemaDescriptor schema) {
        Objects.requireNonNull(schema, "schema");
        if (rawJson == null || rawJson.isBlank()) {
            return malformedBody("Request body is empty");
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(rawJson);
        } catch (IOException ex) {
            return malformedBody("Malformed JSON payload");
        }
        if (root == null || !root.isObject()) {
            return malformedBody("Expected JSON object payload");
        }
        return validateObjectNode((ObjectNode) root, schema);
    }

    public static Outcome<Map<String, Object>> decodeOptionalBody(byte[] rawBytes, SchemaDescriptor schema) {
        Objects.requireNonNull(schema, "schema");
        if (rawBytes == null || rawBytes.length == 0) {
            return validateObjectNode(MAPPER.createObjectNode(), schema);
        }
        String text = new String(rawBytes, StandardCharsets.UTF_8);
        return decodeOptionalBody(text, schema);
    }

    public static Outcome<Map<String, Object>> decodeOptionalBody(String rawJson, SchemaDescriptor schema) {
        Objects.requireNonNull(schema, "schema");
        if (rawJson == null || rawJson.isBlank()) {
            return validateObjectNode(MAPPER.createObjectNode(), schema);
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(rawJson);
        } catch (IOException ex) {
            return malformedBody("Malformed JSON payload");
        }
        if (root == null || !root.isObject()) {
            return malformedBody("Expected JSON object payload");
        }
        return validateObjectNode((ObjectNode) root, schema);
    }

    public static Outcome<Map<String, Object>> validateObjectNode(ObjectNode objNode, SchemaDescriptor schema) {
        List<FieldViolation> violations = new ArrayList<>();
        Map<String, Object> parsed = readObjectInternal(objNode, schema, "", violations);
        if (!violations.isEmpty()) {
            List<FieldViolation> snapshot = List.copyOf(violations);
            return Outcome.err(
                    "ValidationErr",
                    Map.of("violations", snapshot),
                    Map.of("schema", schema.name(), "violationCount", snapshot.size())
            );
        }
        return Outcome.ok(parsed);
    }

    private static Map<String, Object> readObjectInternal(
            ObjectNode objNode,
            SchemaDescriptor schema,
            String pathPrefix,
            List<FieldViolation> violations
    ) {
        if (!schema.additionalPropertiesAllowed()) {
            Iterator<String> fieldNames = objNode.fieldNames();
            while (fieldNames.hasNext()) {
                String key = fieldNames.next();
                if (!schema.fieldsByName().containsKey(key)) {
                    violations.add(new FieldViolation(qualify(pathPrefix, key), "Unknown field"));
                }
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        for (FieldDescriptor fd : schema.fields()) {
            String fieldPath = qualify(pathPrefix, fd.name());
            boolean hasField = objNode.has(fd.name());
            JsonNode rawNode = objNode.get(fd.name());

            if (!hasField) {
                if (fd.defaultValue() != null) {
                    result.put(fd.name(), fd.defaultValue());
                } else if (fd.kind() == FieldKind.OPT) {
                    result.put(fd.name(), Opt.none());
                } else if (fd.required()) {
                    violations.add(new FieldViolation(fieldPath, "Field is required"));
                }
                continue;
            }

            if (rawNode == null || rawNode.isNull()) {
                if (fd.kind() == FieldKind.OPT) {
                    result.put(fd.name(), fd.defaultValue() != null ? Opt.some(fd.defaultValue()) : Opt.none());
                } else {
                    violations.add(new FieldViolation(fieldPath, "Field must not be null"));
                }
                continue;
            }

            Object converted = validateFieldValue(rawNode, fd, fieldPath, violations);
            if (converted != null) {
                result.put(fd.name(), converted);
            }
        }
        return Collections.unmodifiableMap(result);
    }

    private static Object validateFieldValue(
            JsonNode node,
            FieldDescriptor fd,
            String fieldPath,
            List<FieldViolation> violations
    ) {
        return switch (fd.kind()) {
            case OPT -> {
                FieldDescriptor inner = Objects.requireNonNull(fd.elementDescriptor(), "OPT requires elementDescriptor");
                int before = violations.size();
                Object val = validateFieldValue(node, inner, fieldPath, violations);
                yield violations.size() == before && val != null ? Opt.some(val) : null;
            }
            case STR -> validateString(node, fd, fieldPath, violations);
            case ENUM -> validateEnum(node, fd, fieldPath, violations);
            case INT -> validateInt(node, fd, fieldPath, violations);
            case DEC -> validateDecimal(node, fd, fieldPath, violations);
            case BOOL -> {
                if (!node.isBoolean()) {
                    violations.add(new FieldViolation(fieldPath, "Expected boolean value"));
                    yield null;
                }
                yield node.booleanValue();
            }
            case UUID -> {
                if (!node.isTextual()) {
                    violations.add(new FieldViolation(fieldPath, "Expected UUID string"));
                    yield null;
                }
                Outcome<UUID> parsed = parseStrictUuid(node.textValue());
                if (parsed instanceof Outcome.Ok<UUID> ok) {
                    yield ok.value();
                }
                violations.add(new FieldViolation(fieldPath, "Invalid UUID format"));
                yield null;
            }
            case TIME -> {
                if (!node.isTextual()) {
                    violations.add(new FieldViolation(fieldPath, "Expected ISO-8601 timestamp string"));
                    yield null;
                }
                try {
                    yield Instant.parse(node.textValue());
                } catch (DateTimeParseException ex) {
                    violations.add(new FieldViolation(fieldPath, "Invalid ISO-8601 timestamp"));
                    yield null;
                }
            }
            case BYTES -> {
                if (!node.isTextual()) {
                    violations.add(new FieldViolation(fieldPath, "Expected base64 string"));
                    yield null;
                }
                try {
                    yield Base64.getDecoder().decode(node.textValue());
                } catch (IllegalArgumentException ex) {
                    violations.add(new FieldViolation(fieldPath, "Invalid base64 payload"));
                    yield null;
                }
            }
            case LIST -> {
                if (!node.isArray()) {
                    violations.add(new FieldViolation(fieldPath, "Expected array"));
                    yield null;
                }
                FieldDescriptor elemDesc = Objects.requireNonNull(fd.elementDescriptor(), "LIST requires elementDescriptor");
                List<Object> items = new ArrayList<>(node.size());
                int idx = 0;
                for (JsonNode elem : node) {
                    String elemPath = fieldPath + "[" + idx + "]";
                    if (elem == null || elem.isNull()) {
                        if (elemDesc.kind() == FieldKind.OPT) {
                            items.add(Opt.none());
                        } else {
                            violations.add(new FieldViolation(elemPath, "Array element must not be null"));
                        }
                    } else {
                        Object v = validateFieldValue(elem, elemDesc, elemPath, violations);
                        if (v != null) {
                            items.add(v);
                        }
                    }
                    idx++;
                }
                yield Collections.unmodifiableList(items);
            }
            case RECORD -> {
                if (!node.isObject()) {
                    violations.add(new FieldViolation(fieldPath, "Expected nested object"));
                    yield null;
                }
                SchemaDescriptor nested = Objects.requireNonNull(fd.nestedSchema(), "RECORD requires nestedSchema");
                yield readObjectInternal((ObjectNode) node, nested, fieldPath, violations);
            }
        };
    }

    private static String validateString(
            JsonNode node,
            FieldDescriptor fd,
            String fieldPath,
            List<FieldViolation> violations
    ) {
        if (!node.isTextual()) {
            violations.add(new FieldViolation(fieldPath, "Expected string value"));
            return null;
        }
        String val = node.textValue();
        boolean ok = true;
        if (fd.minLen() != null && val.length() < fd.minLen()) {
            violations.add(new FieldViolation(fieldPath, "Length must be >= " + fd.minLen()));
            ok = false;
        }
        if (fd.maxLen() != null && val.length() > fd.maxLen()) {
            violations.add(new FieldViolation(fieldPath, "Length must be <= " + fd.maxLen()));
            ok = false;
        }
        if (fd.pattern() != null && !fd.pattern().matcher(val).matches()) {
            violations.add(new FieldViolation(fieldPath, "Value does not match required format"));
            ok = false;
        }
        return ok ? val : null;
    }

    private static String validateEnum(
            JsonNode node,
            FieldDescriptor fd,
            String fieldPath,
            List<FieldViolation> violations
    ) {
        if (!node.isTextual()) {
            violations.add(new FieldViolation(fieldPath, "Expected enum string value"));
            return null;
        }
        String val = node.textValue();
        if (!fd.enumValues().contains(val)) {
            violations.add(new FieldViolation(fieldPath, "Unsupported enum value; allowed: " + fd.enumValues()));
            return null;
        }
        return val;
    }

    private static Integer validateInt(
            JsonNode node,
            FieldDescriptor fd,
            String fieldPath,
            List<FieldViolation> violations
    ) {
        if (!node.isIntegralNumber() || !node.canConvertToInt()) {
            violations.add(new FieldViolation(fieldPath, "Expected exact 32-bit integer"));
            return null;
        }
        int val = node.intValue();
        boolean ok = true;
        if (fd.minInt() != null && val < fd.minInt()) {
            violations.add(new FieldViolation(fieldPath, "Must be >= " + fd.minInt()));
            ok = false;
        }
        if (fd.maxInt() != null && val > fd.maxInt()) {
            violations.add(new FieldViolation(fieldPath, "Must be <= " + fd.maxInt()));
            ok = false;
        }
        return ok ? val : null;
    }

    private static BigDecimal validateDecimal(
            JsonNode node,
            FieldDescriptor fd,
            String fieldPath,
            List<FieldViolation> violations
    ) {
        if (!node.isNumber()) {
            violations.add(new FieldViolation(fieldPath, "Expected decimal number"));
            return null;
        }
        BigDecimal val = node.decimalValue();
        boolean ok = true;
        if (fd.minDec() != null && val.compareTo(fd.minDec()) < 0) {
            violations.add(new FieldViolation(fieldPath, "Must be >= " + fd.minDec().toPlainString()));
            ok = false;
        }
        if (fd.exclusiveMinDec() != null && val.compareTo(fd.exclusiveMinDec()) <= 0) {
            violations.add(new FieldViolation(fieldPath, "Must be > " + fd.exclusiveMinDec().toPlainString()));
            ok = false;
        }
        if (fd.maxDec() != null && val.compareTo(fd.maxDec()) > 0) {
            violations.add(new FieldViolation(fieldPath, "Must be <= " + fd.maxDec().toPlainString()));
            ok = false;
        }
        return ok ? val : null;
    }

    private static String qualify(String prefix, String field) {
        return (prefix == null || prefix.isEmpty()) ? field : prefix + "." + field;
    }

    private static Outcome<Map<String, Object>> malformedBody(String reason) {
        return Outcome.err("MalformedBody", Map.of("msg", reason), Map.of("port", "Http", "reason", reason));
    }

    public static String writeString(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize JSON payload", ex);
        }
    }

    public static byte[] writeBytes(Object value) {
        return writeString(value).getBytes(StandardCharsets.UTF_8);
    }

    public static JsonNode readTree(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (IOException ex) {
            throw new IllegalArgumentException("Invalid JSON input", ex);
        }
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> readMap(String json) {
        try {
            return MAPPER.readValue(json, LinkedHashMap.class);
        } catch (IOException ex) {
            throw new IllegalArgumentException("Invalid JSON object input", ex);
        }
    }
}
