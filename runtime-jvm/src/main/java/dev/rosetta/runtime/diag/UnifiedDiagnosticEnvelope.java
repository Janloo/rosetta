package dev.rosetta.runtime.diag;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import dev.rosetta.runtime.core.StrictJsonCodec;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Compact 8-key Unified AI Diagnostic Envelope (~40-100 tokens, zero prose, single-line JSON)
 * shared across compile-time and runtime failures.
 */
@JsonPropertyOrder({"stage", "code", "origin", "cause", "slice", "expect", "cap", "fix"})
public record UnifiedDiagnosticEnvelope(
        @JsonProperty("stage") String stage,
        @JsonProperty("code") String code,
        @JsonProperty("origin") String origin,
        @JsonProperty("cause") Map<String, Object> cause,
        @JsonProperty("slice") Map<String, Object> slice,
        @JsonProperty("expect") List<String> expect,
        @JsonProperty("cap") String cap,
        @JsonProperty("fix") List<String> fix
) {
    @JsonCreator
    public UnifiedDiagnosticEnvelope {
        Objects.requireNonNull(stage, "stage");
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(origin, "origin");
        cause = freezeMap(cause);
        slice = freezeMap(slice);
        expect = expect == null ? List.of() : List.copyOf(expect);
        fix = fix == null ? List.of() : List.copyOf(fix);
    }

    public String toJsonLine() {
        return StrictJsonCodec.writeString(this);
    }

    public static UnifiedDiagnosticEnvelope fromJson(String json) {
        try {
            return StrictJsonCodec.mapper().readValue(json, UnifiedDiagnosticEnvelope.class);
        } catch (IOException ex) {
            throw new IllegalArgumentException("Invalid UnifiedDiagnosticEnvelope JSON", ex);
        }
    }

    private static Map<String, Object> freezeMap(Map<String, Object> src) {
        if (src == null || src.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(src));
    }
}
