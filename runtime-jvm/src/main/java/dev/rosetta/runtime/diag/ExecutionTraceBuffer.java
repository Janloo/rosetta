package dev.rosetta.runtime.diag;

import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.core.StrictJsonCodec;
import dev.rosetta.runtime.port.db.TxHandle;
import dev.rosetta.runtime.port.mem.JvmSha256Port;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Per-invocation execution trace buffer recording SSA node value snapshots
 * and ordered {@code Port} boundary interactions for causal slicing and replay capsules.
 */
public final class ExecutionTraceBuffer {

    public record NodeSnapshot(String nodeId, int topoIndex, Object value) {
        public NodeSnapshot {
            Objects.requireNonNull(nodeId, "nodeId");
        }
    }

    public record PortCallRecord(
            int seq,
            String nodeId,
            String port,
            String op,
            String argsHash,
            Outcome<?> outcome
    ) {
        public PortCallRecord {
            Objects.requireNonNull(nodeId, "nodeId");
            Objects.requireNonNull(port, "port");
            Objects.requireNonNull(op, "op");
            Objects.requireNonNull(argsHash, "argsHash");
            Objects.requireNonNull(outcome, "outcome");
        }
    }

    private final Map<String, NodeSnapshot> snapshots = new LinkedHashMap<>();
    private final List<PortCallRecord> portCalls = new ArrayList<>();
    private String currentNodeId = "entry";
    private int currentTopoIndex = 0;

    public void enterNode(String nodeId, int topoIndex) {
        this.currentNodeId = Objects.requireNonNull(nodeId, "nodeId");
        this.currentTopoIndex = topoIndex;
    }

    public String currentNodeId() {
        return currentNodeId;
    }

    public int currentTopoIndex() {
        return currentTopoIndex;
    }

    public void recordNode(String nodeId, int topoIndex, Object value) {
        Objects.requireNonNull(nodeId, "nodeId");
        this.currentNodeId = nodeId;
        this.currentTopoIndex = topoIndex;
        snapshots.put(nodeId, new NodeSnapshot(nodeId, topoIndex, value));
    }

    public <T> T traceNode(String nodeId, int topoIndex, T value) {
        recordNode(nodeId, topoIndex, value);
        return value;
    }

    public <T> Outcome<T> recordPortCall(
            String nodeId,
            String port,
            String op,
            Object argsForHash,
            Outcome<T> outcome
    ) {
        return recordPortCallWithHash(nodeId, port, op, computeArgsHash(argsForHash), outcome);
    }

    public <T> Outcome<T> recordPortCallWithHash(
            String nodeId,
            String port,
            String op,
            String precomputedArgsHash,
            Outcome<T> outcome
    ) {
        String effectiveNode = (nodeId == null || nodeId.isBlank()) ? currentNodeId : nodeId;
        int seq = portCalls.size();
        String hash = precomputedArgsHash == null ? "0000000000000000" : precomputedArgsHash;
        portCalls.add(new PortCallRecord(seq, effectiveNode, port, op, hash, outcome));
        return outcome;
    }

    public List<NodeSnapshot> executedNodes() {
        return List.copyOf(snapshots.values());
    }

    public Map<String, NodeSnapshot> snapshotsByNodeId() {
        return Collections.unmodifiableMap(snapshots);
    }

    public List<PortCallRecord> portCalls() {
        return Collections.unmodifiableList(portCalls);
    }

    public Optional<PortCallRecord> lastFailedPortCall() {
        for (int i = portCalls.size() - 1; i >= 0; i--) {
            PortCallRecord rec = portCalls.get(i);
            if (rec.outcome().isErr()) {
                return Optional.of(rec);
            }
        }
        return Optional.empty();
    }

    public static String computeArgsHash(Object args) {
        if (args == null) {
            return "0000000000000000";
        }
        String canonical;
        try {
            Object safe = sanitizeForHash(args);
            canonical = StrictJsonCodec.writeString(safe);
        } catch (RuntimeException ex) {
            canonical = String.valueOf(args);
        }
        String full = JvmSha256Port.INSTANCE.sha256Hex(canonical.getBytes(StandardCharsets.UTF_8));
        return full.substring(0, 16);
    }

    private static Object sanitizeForHash(Object val) {
        if (val instanceof TxHandle tx) {
            return tx.txId();
        }
        if (val instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object elem : list) {
                out.add(sanitizeForHash(elem));
            }
            return out;
        }
        if (val instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>(map.size());
            for (Map.Entry<?, ?> e : map.entrySet()) {
                out.put(String.valueOf(e.getKey()), sanitizeForHash(e.getValue()));
            }
            return out;
        }
        return val;
    }
}
