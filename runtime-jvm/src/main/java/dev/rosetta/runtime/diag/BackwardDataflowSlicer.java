package dev.rosetta.runtime.diag;

import dev.rosetta.runtime.core.Sensitivity;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Computes the minimal causal upstream dataflow subgraph from a failing {@code originNode}
 * by walking executed incoming edges in reverse topological order and scrubbing sensitive fields.
 */
public final class BackwardDataflowSlicer {

    private BackwardDataflowSlicer() {
    }

    public static Map<String, Object> slice(
            String artifactName,
            String failingNodeId,
            DagIndex dagIndex,
            ExecutionTraceBuffer trace,
            PrivacyScrubber scrubber
    ) {
        Objects.requireNonNull(trace, "trace");
        PrivacyScrubber effectiveScrubber = scrubber == null ? PrivacyScrubber.defaultInstance() : scrubber;
        Map<String, ExecutionTraceBuffer.NodeSnapshot> executed = trace.snapshotsByNodeId();
        if (executed.isEmpty()) {
            return Map.of();
        }

        DagIndex.ArtifactDagInfo dag = dagIndex == null ? null : dagIndex.artifact(artifactName);
        if (dag == null || dag.node(failingNodeId) == null) {
            return fallbackTraceSlice(failingNodeId, dag, executed, effectiveScrubber);
        }

        Set<String> visited = new LinkedHashSet<>();
        Deque<String> worklist = new ArrayDeque<>();
        DagIndex.NodeDagInfo originInfo = dag.node(failingNodeId);
        for (String upstream : originInfo.incomingEdges()) {
            if (executed.containsKey(upstream) && visited.add(upstream)) {
                worklist.add(upstream);
            }
        }

        while (!worklist.isEmpty()) {
            String current = worklist.removeFirst();
            DagIndex.NodeDagInfo info = dag.node(current);
            if (info == null) {
                continue;
            }
            for (String parent : info.incomingEdges()) {
                if (executed.containsKey(parent) && visited.add(parent)) {
                    worklist.add(parent);
                }
            }
        }

        List<ExecutionTraceBuffer.NodeSnapshot> causalSnapshots = new ArrayList<>(visited.size());
        for (String nodeId : visited) {
            ExecutionTraceBuffer.NodeSnapshot snap = executed.get(nodeId);
            if (snap != null) {
                causalSnapshots.add(snap);
            }
        }
        causalSnapshots.sort(Comparator.comparingInt(ExecutionTraceBuffer.NodeSnapshot::topoIndex));

        Map<String, Object> result = new LinkedHashMap<>(causalSnapshots.size());
        for (ExecutionTraceBuffer.NodeSnapshot snap : causalSnapshots) {
            Map<String, Sensitivity> sens = dag.sensitivitiesForNode(snap.nodeId());
            Sensitivity selfSens = sens.getOrDefault("$self", Sensitivity.NONE);
            Object scrubbed = effectiveScrubber.scrubForDiagnostic(snap.value(), selfSens, sens);
            result.put(snap.nodeId(), scrubbed);
        }
        return Collections.unmodifiableMap(result);
    }

    private static Map<String, Object> fallbackTraceSlice(
            String failingNodeId,
            DagIndex.ArtifactDagInfo dag,
            Map<String, ExecutionTraceBuffer.NodeSnapshot> executed,
            PrivacyScrubber scrubber
    ) {
        ExecutionTraceBuffer.NodeSnapshot failSnap = executed.get(failingNodeId);
        int cutoff = failSnap != null ? failSnap.topoIndex() : Integer.MAX_VALUE;
        Map<String, Sensitivity> sens = dag != null ? dag.schemaFieldSensitivities() : Map.of();

        List<ExecutionTraceBuffer.NodeSnapshot> ordered = new ArrayList<>();
        for (ExecutionTraceBuffer.NodeSnapshot snap : executed.values()) {
            if (!snap.nodeId().equals(failingNodeId) && snap.topoIndex() <= cutoff) {
                ordered.add(snap);
            }
        }
        ordered.sort(Comparator.comparingInt(ExecutionTraceBuffer.NodeSnapshot::topoIndex));

        Map<String, Object> out = new LinkedHashMap<>(ordered.size());
        for (ExecutionTraceBuffer.NodeSnapshot snap : ordered) {
            out.put(snap.nodeId(), scrubber.scrubForDiagnostic(snap.value(), Sensitivity.NONE, sens));
        }
        return Collections.unmodifiableMap(out);
    }
}
