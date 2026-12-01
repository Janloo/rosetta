package dev.rosetta.runtime.diag;

import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.core.Sensitivity;
import dev.rosetta.runtime.port.db.TxHandle;
import dev.rosetta.runtime.port.mem.JvmSha256Port;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Records GDPR-scrubbed / pseudonymized {@link ReplayCapsule}s and synthesizes
 * canonical {@link UnifiedDiagnosticEnvelope}s from runtime port traces.
 */
public final class ReplayCapsuleRecorder {

    private static final int MAX_CAUSE_ENTRIES = 2;
    private static final int MAX_SLICE_ENTRIES = 2;
    private static final int MAX_SLICE_CHARS = 64;
    private static final int MAX_VALUE_CHARS = 16;
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final Pattern ISO_TIME_PATTERN = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}T.*");
    private static final List<String> PREFERRED_CAUSE_KEYS = List.of(
            "sql", "op", "ck", "constraint", "errno", "kind", "field",
            "entity", "expected_ver", "actual_ver", "actual", "retryable", "reason", "exception", "port"
    );

    private ReplayCapsuleRecorder() {
    }

    public static ReplayCapsule recordFault(
            String artifactName,
            String artifactHash,
            long seed,
            Object triggerInput,
            ExecutionTraceBuffer trace,
            DagIndex dagIndex,
            PrivacyScrubber scrubber
    ) {
        Objects.requireNonNull(artifactName, "artifactName");
        Objects.requireNonNull(trace, "trace");
        PrivacyScrubber effectiveScrubber = scrubber == null ? PrivacyScrubber.defaultInstance() : scrubber;
        DagIndex.ArtifactDagInfo dagInfo = dagIndex == null ? null : dagIndex.artifact(artifactName);
        Map<String, Sensitivity> sensitivities = dagInfo == null ? Map.of() : dagInfo.schemaFieldSensitivities();

        Optional<ExecutionTraceBuffer.PortCallRecord> failedCall = trace.lastFailedPortCall();
        String originNode = failedCall
                .map(ExecutionTraceBuffer.PortCallRecord::nodeId)
                .orElseGet(trace::currentNodeId);

        Object scrubbedIngress = effectiveScrubber.scrubForCapsule(triggerInput, Sensitivity.NONE, sensitivities);

        List<ReplayCapsule.RecordedPortCall> recordedLog = new ArrayList<>(trace.portCalls().size());
        for (ExecutionTraceBuffer.PortCallRecord call : trace.portCalls()) {
            Map<String, Sensitivity> nodeSens = dagInfo == null
                    ? sensitivities
                    : dagInfo.sensitivitiesForNode(call.nodeId());
            Outcome<?> sanitizedOutcome = sanitizePortOutcome(call.outcome(), effectiveScrubber, nodeSens);
            recordedLog.add(new ReplayCapsule.RecordedPortCall(
                    call.seq(),
                    call.nodeId(),
                    call.port(),
                    call.op(),
                    call.argsHash(),
                    ReplayCapsule.RecordedOutcome.fromOutcome(sanitizedOutcome)
            ));
        }

        String idMaterial = artifactName + "|" + originNode + "|" + recordedLog.size() + "|" + seed;
        String capId = "cap:" + JvmSha256Port.INSTANCE
                .sha256Hex(idMaterial.getBytes(StandardCharsets.UTF_8))
                .substring(0, 6);

        UnifiedDiagnosticEnvelope diag = buildDiagnosticFromTrace(
                artifactName,
                originNode,
                failedCall.orElse(null),
                trace,
                dagIndex,
                effectiveScrubber,
                capId
        );

        String resolvedHash = artifactHash != null
                ? artifactHash
                : (dagInfo != null ? dagInfo.artifactHash() : "h:unknown");

        return new ReplayCapsule(
                ReplayCapsule.VERSION,
                capId,
                artifactName,
                resolvedHash,
                seed,
                scrubbedIngress,
                recordedLog,
                originNode,
                diag
        );
    }

    public static UnifiedDiagnosticEnvelope buildDiagnosticFromTrace(
            String artifactName,
            String originNode,
            ExecutionTraceBuffer.PortCallRecord failedCall,
            ExecutionTraceBuffer trace,
            DagIndex dagIndex,
            PrivacyScrubber scrubber,
            String capsuleId
    ) {
        PrivacyScrubber effectiveScrubber = scrubber == null ? PrivacyScrubber.defaultInstance() : scrubber;
        Map<String, Object> rawSlice = BackwardDataflowSlicer.slice(
                artifactName, originNode, dagIndex, trace, effectiveScrubber);
        Map<String, Object> slice = compactSlice(artifactName, originNode, dagIndex, rawSlice);

        String stage = "PORT";
        String code = "BUG_INTERNAL";
        Map<String, Object> cause = Map.of("reason", "Unhandled fault");
        List<String> expect = List.of("ok", "fault");
        List<String> fix = List.of("inspect_node", originNode);

        DagIndex.ArtifactDagInfo dagInfo = dagIndex == null ? null : dagIndex.artifact(artifactName);
        Map<String, Sensitivity> schemaSensitivities = dagInfo == null ? Map.of() : dagInfo.schemaFieldSensitivities();

        if (failedCall != null && failedCall.outcome() instanceof Outcome.Err<?> err) {
            String variant = err.variant();
            Map<String, Object> rawCause = err.causeMeta().isEmpty() ? err.fields() : err.causeMeta();
            Object scrubbedObj = effectiveScrubber.scrubForDiagnostic(
                    rawCause, Sensitivity.NONE, schemaSensitivities);
            @SuppressWarnings("unchecked")
            Map<String, Object> scrubbedCause = scrubbedObj instanceof Map<?, ?> m
                    ? (Map<String, Object>) m
                    : Map.of("reason", String.valueOf(scrubbedObj));
            cause = compactCause(scrubbedCause);
            if ("Ext".equals(failedCall.port()) || "ExtErr".equals(variant)) {
                stage = "FFI";
                code = "EXT_FFI";
                expect = List.of("ext_ok", "ExtErr");
                fix = List.of("wire_error", originNode, "ExtErr");
            } else if ("Fs".equals(failedCall.port()) || "IoFail".equals(variant)) {
                stage = "PORT";
                code = "FS_IO";
                expect = List.of("fs_ok", "IoFail");
                fix = List.of("wire_error", originNode, "IoFail");
            } else if ("Unique".equals(variant) || "Check".equals(variant) || "FkConflict".equals(variant)) {
                stage = "PORT";
                code = "DB_CONSTRAINT";
                expect = List.of("schema_ok", variant);
                fix = List.of("wire_error", originNode, variant);
            } else if ("VersionConflict".equals(variant)) {
                stage = "PORT";
                code = "CONCURRENCY";
                expect = List.of("ver_match", "VersionConflict");
                fix = List.of("wire_error", originNode, "VersionConflict");
            } else if ("NotFound".equals(variant)) {
                stage = "PORT";
                code = "NOT_FOUND";
                expect = List.of("row_ok", "NotFound");
                fix = List.of("wire_error", originNode, "NotFound");
            } else if ("DbIo".equals(variant)) {
                stage = "PORT";
                code = "DB_CONNECTIVITY";
                expect = List.of("db_ok", "DbIo");
                fix = List.of("wire_error", originNode, "DbIo");
            }
        }

        return new UnifiedDiagnosticEnvelope(
                stage,
                code,
                artifactName + "#" + originNode,
                cause,
                slice,
                expect,
                capsuleId,
                fix
        );
    }

    private static Map<String, Object> compactCause(Map<String, Object> rawCause) {
        if (rawCause == null || rawCause.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>(MAX_CAUSE_ENTRIES);
        Object ckVal = rawCause.get("ck");
        for (String key : PREFERRED_CAUSE_KEYS) {
            if (out.size() >= MAX_CAUSE_ENTRIES) {
                break;
            }
            if (!rawCause.containsKey(key)) {
                continue;
            }
            Object val = rawCause.get(key);
            if ("constraint".equals(key) && ckVal != null && ckVal.equals(val)) {
                continue;
            }
            out.put(key, trimScalar(val, 28));
        }
        if (out.size() < MAX_CAUSE_ENTRIES) {
            for (Map.Entry<String, Object> e : rawCause.entrySet()) {
                if (out.size() >= MAX_CAUSE_ENTRIES) {
                    break;
                }
                if (!out.containsKey(e.getKey()) && !("constraint".equals(e.getKey()) && ckVal != null)) {
                    out.put(e.getKey(), trimScalar(e.getValue(), 28));
                }
            }
        }
        return Collections.unmodifiableMap(out);
    }

    private static Map<String, Object> compactSlice(
            String artifactName,
            String originNode,
            DagIndex dagIndex,
            Map<String, Object> fullSlice
    ) {
        if (fullSlice == null || fullSlice.isEmpty()) {
            return Map.of();
        }
        DagIndex.ArtifactDagInfo dag = dagIndex == null ? null : dagIndex.artifact(artifactName);
        DagIndex.NodeDagInfo originInfo = dag == null ? null : dag.node(originNode);

        Set<String> candidateNodes = new LinkedHashSet<>();
        if (originInfo != null && !originInfo.incomingEdges().isEmpty()) {
            for (String edge : originInfo.incomingEdges()) {
                if (fullSlice.containsKey(edge)) {
                    candidateNodes.add(edge);
                }
            }
        }
        if (candidateNodes.isEmpty()) {
            List<String> keys = new ArrayList<>(fullSlice.keySet());
            int start = Math.max(0, keys.size() - MAX_SLICE_ENTRIES);
            for (int i = start; i < keys.size(); i++) {
                candidateNodes.add(keys.get(i));
            }
        }

        Map<String, Object> out = new LinkedHashMap<>(MAX_SLICE_ENTRIES);
        int approxChars = 0;
        for (String nodeId : candidateNodes) {
            if (out.size() >= MAX_SLICE_ENTRIES || (!out.isEmpty() && approxChars >= MAX_SLICE_CHARS)) {
                break;
            }
            Object val = fullSlice.get(nodeId);
            if (val instanceof Map<?, ?> mapVal) {
                extractMapSliceEntries(nodeId, mapVal, out);
            } else if (val instanceof List<?> listVal) {
                String summary = "list(" + listVal.size() + ")";
                int entryCost = nodeId.length() + summary.length() + 6;
                if (out.isEmpty() || approxChars + entryCost <= MAX_SLICE_CHARS) {
                    out.put(nodeId, summary);
                    approxChars += entryCost;
                }
            } else if (val != null) {
                Object trimmed = trimScalar(val, MAX_VALUE_CHARS);
                int entryCost = nodeId.length() + String.valueOf(trimmed).length() + 6;
                if (out.isEmpty() || approxChars + entryCost <= MAX_SLICE_CHARS) {
                    out.put(nodeId, trimmed);
                    approxChars += entryCost;
                }
            }
        }
        return Collections.unmodifiableMap(out);
    }

    private static void extractMapSliceEntries(String nodeId, Map<?, ?> mapVal, Map<String, Object> out) {
        for (Map.Entry<?, ?> entry : mapVal.entrySet()) {
            if (out.size() >= MAX_SLICE_ENTRIES) {
                return;
            }
            Object v = entry.getValue();
            if (v == null || v instanceof Map<?, ?> || v instanceof List<?>) {
                continue;
            }
            String s = String.valueOf(v);
            if (UUID_PATTERN.matcher(s).matches() || ISO_TIME_PATTERN.matcher(s).matches()) {
                continue;
            }
            out.put(nodeId + "." + entry.getKey(), trimScalar(v, MAX_VALUE_CHARS));
        }
        if (out.isEmpty()) {
            for (Map.Entry<?, ?> entry : mapVal.entrySet()) {
                if (out.size() >= MAX_SLICE_ENTRIES) {
                    return;
                }
                if (entry.getValue() != null) {
                    out.put(nodeId + "." + entry.getKey(), trimScalar(entry.getValue(), MAX_VALUE_CHARS));
                }
            }
        }
    }

    private static Object trimScalar(Object val, int maxChars) {
        if (val == null || val instanceof Number || val instanceof Boolean) {
            return val;
        }
        if (val instanceof byte[] bytes) {
            return "bytes(" + bytes.length + ")";
        }
        String s = String.valueOf(val);
        if (PrivacyScrubber.REDACTED.equals(s) || s.startsWith("hmac:")) {
            return s;
        }
        if (UUID_PATTERN.matcher(s).matches()) {
            return "u:" + s.substring(0, 8);
        }
        return s.length() <= maxChars ? s : s.substring(0, maxChars);
    }

    private static Outcome<?> sanitizePortOutcome(
            Outcome<?> outcome,
            PrivacyScrubber scrubber,
            Map<String, Sensitivity> sensitivities
    ) {
        if (outcome instanceof Outcome.Ok<?> ok && ok.value() instanceof TxHandle tx) {
            return Outcome.ok(tx.txId());
        }
        return (Outcome<?>) scrubber.scrubForCapsule(outcome, Sensitivity.NONE, sensitivities);
    }
}
