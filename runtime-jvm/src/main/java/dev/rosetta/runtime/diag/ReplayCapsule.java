package dev.rosetta.runtime.diag;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.core.StrictJsonCodec;
import dev.rosetta.runtime.port.http.HttpIngress;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Self-contained deterministic Replay Capsule ({@code capsule_version: "0.1"}) enabling
 * {@code < 5 ms} in-memory reproduction of runtime Port/FFI/internal failures without
 * starting databases, filesystems, or HTTP servers.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ReplayCapsule(
        @JsonProperty("capsule_version") String capsuleVersion,
        @JsonProperty("capsule_id") String capsuleId,
        @JsonProperty("artifact") String artifact,
        @JsonProperty("artifact_hash") String artifactHash,
        @JsonProperty("seed") long seed,
        @JsonProperty("ingress") Object ingress,
        @JsonProperty("port_log") List<RecordedPortCall> portLog,
        @JsonProperty("origin_node") String originNode,
        @JsonProperty("expected_diagnostic") UnifiedDiagnosticEnvelope expectedDiagnostic
) {
    public static final String VERSION = "0.1";

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RecordedOutcome(
            @JsonProperty("ok") boolean ok,
            @JsonProperty("value") Object value,
            @JsonProperty("variant") String variant,
            @JsonProperty("fields") Map<String, Object> fields,
            @JsonProperty("causeMeta") Map<String, Object> causeMeta
    ) {
        @JsonCreator
        public RecordedOutcome {
            fields = fields == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(fields));
            causeMeta = causeMeta == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(causeMeta));
        }

        public static RecordedOutcome fromOutcome(Outcome<?> outcome) {
            if (outcome instanceof Outcome.Ok<?> okVal) {
                return new RecordedOutcome(true, okVal.value(), null, Map.of(), Map.of());
            }
            Outcome.Err<?> err = (Outcome.Err<?>) outcome;
            return new RecordedOutcome(false, null, err.variant(), err.fields(), err.causeMeta());
        }

        public Outcome<Object> toOutcome() {
            if (ok) {
                return Outcome.ok(value);
            }
            return Outcome.err(variant == null ? "UnknownErr" : variant, fields, causeMeta);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RecordedPortCall(
            @JsonProperty("seq") int seq,
            @JsonProperty("nodeId") String nodeId,
            @JsonProperty("port") String port,
            @JsonProperty("op") String op,
            @JsonProperty("argsHash") String argsHash,
            @JsonProperty("outcome") RecordedOutcome outcome
    ) {
        @JsonCreator
        public RecordedPortCall {
            Objects.requireNonNull(nodeId, "nodeId");
            Objects.requireNonNull(port, "port");
            Objects.requireNonNull(op, "op");
            Objects.requireNonNull(argsHash, "argsHash");
            Objects.requireNonNull(outcome, "outcome");
        }
    }

    @JsonCreator
    public ReplayCapsule {
        capsuleVersion = (capsuleVersion == null || capsuleVersion.isBlank()) ? VERSION : capsuleVersion;
        Objects.requireNonNull(capsuleId, "capsuleId");
        Objects.requireNonNull(artifact, "artifact");
        artifactHash = (artifactHash == null || artifactHash.isBlank()) ? "h:unknown" : artifactHash;
        ingress = rehydrateIngress(ingress);
        portLog = portLog == null ? List.of() : List.copyOf(portLog);
    }

    public String toJson() {
        return StrictJsonCodec.writeString(this);
    }

    public static ReplayCapsule fromJson(String json) {
        try {
            return StrictJsonCodec.mapper().readValue(json, ReplayCapsule.class);
        } catch (IOException ex) {
            throw new IllegalArgumentException("Invalid ReplayCapsule JSON", ex);
        }
    }

    @SuppressWarnings("unchecked")
    private static Object rehydrateIngress(Object raw) {
        if (raw instanceof Map<?, ?> map
                && map.containsKey("method")
                && map.containsKey("rawPath")
                && map.containsKey("pathParams")
                && map.containsKey("queryParams")
                && map.containsKey("rawBody")) {
            return new HttpIngress(
                    (String) map.get("method"),
                    (String) map.get("rawPath"),
                    toStringMap(map.get("pathParams")),
                    toStringMap(map.get("queryParams")),
                    (String) map.get("rawBody"),
                    toStringMap(map.get("headers"))
            );
        }
        return raw;
    }

    private static Map<String, String> toStringMap(Object obj) {
        if (!(obj instanceof Map<?, ?> m) || m.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>(m.size());
        for (Map.Entry<?, ?> e : m.entrySet()) {
            out.put(String.valueOf(e.getKey()), e.getValue() == null ? "" : String.valueOf(e.getValue()));
        }
        return out;
    }
}
