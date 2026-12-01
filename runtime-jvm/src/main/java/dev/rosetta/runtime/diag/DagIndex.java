package dev.rosetta.runtime.diag;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.rosetta.runtime.core.Sensitivity;
import dev.rosetta.runtime.core.StrictJsonCodec;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Compiler-exported static Dataflow DAG metadata ({@code META-INF/rosetta/dag-index.json})
 * used at runtime for exact {@link BackwardDataflowSlicer} traversal and GDPR field scrubbing.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class DagIndex {

    public static final String DEFAULT_RESOURCE_PATH = "META-INF/rosetta/dag-index.json";

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record NodeDagInfo(
            @JsonProperty("nodeId") String nodeId,
            @JsonProperty("topoIndex") int topoIndex,
            @JsonProperty("incomingEdges") List<String> incomingEdges,
            @JsonProperty("fieldSensitivities") Map<String, Sensitivity> fieldSensitivities
    ) {
        @JsonCreator
        public NodeDagInfo {
            Objects.requireNonNull(nodeId, "nodeId");
            incomingEdges = incomingEdges == null ? List.of() : List.copyOf(incomingEdges);
            fieldSensitivities = fieldSensitivities == null || fieldSensitivities.isEmpty()
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(fieldSensitivities));
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class ArtifactDagInfo {
        private final String artifactName;
        private final String artifactHash;
        private final List<NodeDagInfo> nodes;
        private final Map<String, Sensitivity> schemaFieldSensitivities;
        private final Map<String, NodeDagInfo> nodesById;

        @JsonCreator
        public ArtifactDagInfo(
                @JsonProperty("artifactName") String artifactName,
                @JsonProperty("artifactHash") String artifactHash,
                @JsonProperty("nodes") List<NodeDagInfo> nodes,
                @JsonProperty("schemaFieldSensitivities") Map<String, Sensitivity> schemaFieldSensitivities
        ) {
            this.artifactName = Objects.requireNonNull(artifactName, "artifactName");
            this.artifactHash = artifactHash == null ? "h:unknown" : artifactHash;
            this.nodes = nodes == null ? List.of() : List.copyOf(nodes);
            this.schemaFieldSensitivities = (schemaFieldSensitivities == null || schemaFieldSensitivities.isEmpty())
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(schemaFieldSensitivities));

            Map<String, NodeDagInfo> idx = new LinkedHashMap<>(this.nodes.size());
            for (NodeDagInfo n : this.nodes) {
                idx.put(n.nodeId(), n);
            }
            this.nodesById = Collections.unmodifiableMap(idx);
        }

        @JsonProperty("artifactName")
        public String artifactName() {
            return artifactName;
        }

        @JsonProperty("artifactHash")
        public String artifactHash() {
            return artifactHash;
        }

        @JsonProperty("nodes")
        public List<NodeDagInfo> nodes() {
            return nodes;
        }

        @JsonProperty("schemaFieldSensitivities")
        public Map<String, Sensitivity> schemaFieldSensitivities() {
            return schemaFieldSensitivities;
        }

        public NodeDagInfo node(String nodeId) {
            return nodesById.get(nodeId);
        }

        public Map<String, Sensitivity> sensitivitiesForNode(String nodeId) {
            NodeDagInfo node = nodesById.get(nodeId);
            if (node == null || node.fieldSensitivities().isEmpty()) {
                return schemaFieldSensitivities;
            }
            if (schemaFieldSensitivities.isEmpty()) {
                return node.fieldSensitivities();
            }
            Map<String, Sensitivity> merged = new LinkedHashMap<>(schemaFieldSensitivities);
            merged.putAll(node.fieldSensitivities());
            return Collections.unmodifiableMap(merged);
        }
    }

    private final String version;
    private final Map<String, ArtifactDagInfo> artifacts;

    @JsonCreator
    public DagIndex(
            @JsonProperty("version") String version,
            @JsonProperty("artifacts") Map<String, ArtifactDagInfo> artifacts
    ) {
        this.version = (version == null || version.isBlank()) ? "0.1" : version;
        this.artifacts = (artifacts == null || artifacts.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(artifacts));
    }

    public static DagIndex empty() {
        return new DagIndex("0.1", Map.of());
    }

    @JsonProperty("version")
    public String version() {
        return version;
    }

    @JsonProperty("artifacts")
    public Map<String, ArtifactDagInfo> artifacts() {
        return artifacts;
    }

    public ArtifactDagInfo artifact(String artifactName) {
        return artifacts.get(artifactName);
    }

    public String toJson() {
        return StrictJsonCodec.writeString(this);
    }

    public static DagIndex fromJson(String json) {
        if (json == null || json.isBlank()) {
            return empty();
        }
        try {
            return StrictJsonCodec.mapper().readValue(json, DagIndex.class);
        } catch (IOException ex) {
            throw new IllegalArgumentException("Invalid DagIndex JSON", ex);
        }
    }

    public static DagIndex fromResource(ClassLoader classLoader) {
        ClassLoader cl = classLoader == null ? Thread.currentThread().getContextClassLoader() : classLoader;
        try (InputStream in = cl.getResourceAsStream(DEFAULT_RESOURCE_PATH)) {
            if (in == null) {
                return empty();
            }
            String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return fromJson(json);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed reading " + DEFAULT_RESOURCE_PATH, ex);
        }
    }
}
